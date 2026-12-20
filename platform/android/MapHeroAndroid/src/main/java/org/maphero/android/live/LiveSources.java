package org.maphero.android.live;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.maphero.android.MapHero;
import org.maphero.android.log.Logger;
import org.maphero.android.maps.Style;
import org.maphero.android.module.http.HttpRequestUtil;
import org.maphero.android.style.sources.GeoJsonSource;
import org.maphero.android.style.sources.Source;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

/**
 * Keeps the Live Tracking sources of one map filled (see {@link LiveStyle} for what a live source is).
 * <p>
 * For each project the style shows it loads the current positions ({@code /live-tracking/projects/{id}/features})
 * and then follows the project's event stream from that point, so nothing between the two is missed. Every
 * source of the project is a GeoJSON source of the map; a change is one {@code setGeoJson} on it, drawn
 * at most four times a second however fast positions arrive. The camera is never touched and the style is
 * never reloaded.
 * <p>
 * It follows the map: a new style (day/night included) keeps the connections and redraws onto the new
 * sources; {@code onStop} closes the connections and {@code onStart} resumes them where they stopped; a
 * dropped connection is retried with backoff; {@code onDestroy} closes everything. All state lives on the
 * main thread; the network is read on background threads.
 */
public final class LiveSources {

  private static final String TAG = "Mbgl-LiveSources";
  private static final String PUBLISHABLE_PREFIX = "mh_pk_";
  private static final String VIEW_TOKEN_PREFIX = "mh_lv_";
  private static final long DRAW_INTERVAL_MS = 250;
  private static final long STATUS_TICK_MS = 30_000;

  /** The server writes a keep-alive every 15 s, so 45 s of silence is a dead connection. */
  private static final OkHttpClient HTTP = new OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .retryOnConnectionFailure(true)
    .build();
  private static final ExecutorService NETWORK = Executors.newCachedThreadPool(runnable -> {
    Thread thread = new Thread(runnable, "MapHero-LiveTracking");
    thread.setDaemon(true);
    return thread;
  });

  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<String, Feed> feeds = new LinkedHashMap<>();
  private final Map<String, String> runtime = new LinkedHashMap<>();
  private Map<String, String> fromStyle = Collections.emptyMap();
  @Nullable private Style style;
  private boolean started = true;
  private boolean destroyed;
  @Nullable private volatile String providedToken;
  private final Runnable statusTick = this::tick;

  public LiveSources() {
    LiveTracking.register(this);
  }

  /* ── the map's side ─────────────────────────────────────────────────────────────────────────── */

  /** Called by the map when a style has finished loading. */
  @MainThread
  public void onStyleLoaded(@NonNull Style loaded) {
    if (destroyed) {
      return;
    }
    style = loaded;
    runtime.clear();   // sources added at runtime belonged to the previous style
    fromStyle = LiveStyle.liveSources(loaded.getJson());
    for (String sourceId : fromStyle.keySet()) {
      ensureSource(sourceId);
    }
    sync(true);
  }

  /**
   * Shows a Live Tracking project in a GeoJSON source of the current style, created when the style does
   * not have one with this id. Layers added on that source draw the project's positions.
   */
  @MainThread
  public void addSource(@NonNull String sourceId, @NonNull String project) {
    if (destroyed || style == null || !style.isFullyLoaded()) {
      throw new IllegalStateException("Add a live source once the style has loaded.");
    }
    ensureSource(sourceId);
    runtime.put(sourceId, project);
    sync(false);
  }

  /** Stops filling a source (the source itself stays in the style until removed from it). */
  @MainThread
  public void removeSource(@NonNull String sourceId) {
    runtime.remove(sourceId);
    if (fromStyle.containsKey(sourceId)) {
      Map<String, String> rest = new LinkedHashMap<>(fromStyle);
      rest.remove(sourceId);
      fromStyle = rest;
    }
    sync(false);
  }

  /** The live sources of the current style: source id -> project id. */
  @NonNull
  public Map<String, String> getSources() {
    Map<String, String> all = new LinkedHashMap<>(fromStyle);
    all.putAll(runtime);
    return all;
  }

  public void onStart() {
    started = true;
    for (Feed feed : feeds.values()) {
      feed.resume();
    }
  }

  public void onStop() {
    started = false;
    for (Feed feed : feeds.values()) {
      feed.pause();
    }
  }

  public void onDestroy() {
    destroyed = true;
    for (Feed feed : feeds.values()) {
      feed.close();
    }
    feeds.clear();
    main.removeCallbacksAndMessages(null);
    style = null;
    LiveTracking.unregister(this);
  }

  /** Any thread: the token or the host changed, so every connection starts again with it. */
  void credentialsChanged() {
    main.post(() -> {
      providedToken = null;
      for (Feed feed : feeds.values()) {
        feed.restart();
      }
    });
  }

  /* ── internals ──────────────────────────────────────────────────────────────────────────────── */

  private void ensureSource(@NonNull String sourceId) {
    Style current = style;
    if (current == null || !current.isFullyLoaded()) {
      return;
    }
    if (current.getSource(sourceId) == null) {
      // The renderer skipped the "live" source it does not know; its layers draw from this one instead.
      current.addSource(new GeoJsonSource(sourceId));
    }
  }

  private void sync(boolean newStyle) {
    Map<String, Set<String>> byProject = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : getSources().entrySet()) {
      Set<String> ids = byProject.get(entry.getValue());
      if (ids == null) {
        ids = new LinkedHashSet<>();
        byProject.put(entry.getValue(), ids);
      }
      ids.add(entry.getKey());
    }
    for (java.util.Iterator<Map.Entry<String, Feed>> it = feeds.entrySet().iterator(); it.hasNext(); ) {
      Map.Entry<String, Feed> entry = it.next();
      if (!byProject.containsKey(entry.getKey())) {
        entry.getValue().close();
        it.remove();
      }
    }
    for (Map.Entry<String, Set<String>> entry : byProject.entrySet()) {
      Feed feed = feeds.get(entry.getKey());
      boolean fresh = feed == null;
      if (fresh) {
        feed = new Feed(entry.getKey());
        feeds.put(entry.getKey(), feed);
      }
      boolean added = !feed.sourceIds.containsAll(entry.getValue());
      feed.sourceIds.clear();
      feed.sourceIds.addAll(entry.getValue());
      if (fresh) {
        if (started) {
          feed.start();
        }
      } else if (newStyle || added) {
        feed.drawNow();   // the new style's sources are empty: show what is already known
      }
    }
    main.removeCallbacks(statusTick);
    if (!feeds.isEmpty()) {
      main.postDelayed(statusTick, STATUS_TICK_MS);
    }
  }

  private void tick() {
    if (destroyed) {
      return;
    }
    long now = System.currentTimeMillis();
    for (Feed feed : feeds.values()) {
      if (!feed.positions.statuses(now).equals(feed.drawnStatuses)) {
        feed.draw();
      }
    }
    if (!feeds.isEmpty()) {
      main.postDelayed(statusTick, STATUS_TICK_MS);
    }
  }

  /** The request headers for a call, resolving the credential. Runs on a background thread. */
  @NonNull
  private Map<String, String> headers(boolean renew) throws LiveException {
    Map<String, String> headers = new HashMap<>(HttpRequestUtil.clientIdentityHeaders());
    String token = LiveTracking.viewingToken();
    LiveTracking.TokenProvider provider = LiveTracking.tokenProvider();
    if (token == null && provider != null) {
      token = renew ? null : providedToken;
      if (token == null) {
        try {
          token = provider.fetchToken();
        } catch (Exception failed) {
          throw new LiveException(0, "The Live Tracking token provider failed: " + failed.getMessage());
        }
        providedToken = token;
      }
      if (token == null || token.isEmpty()) {
        throw new LiveException(401, "The Live Tracking token provider returned no token.");
      }
    }
    if (token != null) {
      headers.put("Authorization", "Bearer " + token);
      return headers;
    }
    String key = MapHero.getApiKey();
    if (key == null || key.isEmpty()) {
      throw new LiveException(401, "There is no API key to read Live Tracking positions with.");
    }
    if (!key.startsWith(PUBLISHABLE_PREFIX) && !key.startsWith(VIEW_TOKEN_PREFIX)) {
      throw new LiveException(401, "Live Tracking needs a publishable API key (mh_pk_) or a viewing token.");
    }
    if (key.startsWith(VIEW_TOKEN_PREFIX)) {
      headers.put("Authorization", "Bearer " + key);
    } else {
      headers.put("X-API-Key", key);
    }
    return headers;
  }

  private static boolean canRenew() {
    return LiveTracking.viewingToken() == null && LiveTracking.tokenProvider() != null;
  }

  static final class LiveException extends Exception {
    final int status;
    final long retryAfterMs;

    LiveException(int status, String message) {
      this(status, message, -1);
    }

    LiveException(int status, String message, long retryAfterMs) {
      super(message);
      this.status = status;
      this.retryAfterMs = retryAfterMs;
    }
  }

  /** One project's snapshot + stream, shared by every live source of this map that shows it. */
  private final class Feed {
    final String project;
    final Set<String> sourceIds = new LinkedHashSet<>();
    final LivePositions positions = new LivePositions();
    String drawnStatuses = "";
    private int generation;
    @Nullable private Call call;
    private boolean closed;
    private boolean paused;
    private boolean needsSnapshot = true;
    private boolean reportedFailure;
    private int attempts;
    private boolean renewed;
    private boolean drawPending;
    private long lastDraw;
    private boolean retryPending;
    private final Runnable retry = () -> {
      retryPending = false;
      connect();
    };
    private final Runnable drawTask = () -> {
      drawPending = false;
      drawNow();
    };

    Feed(String project) {
      this.project = project;
    }

    void start() {
      closed = false;
      paused = false;
      connect();
    }

    void pause() {
      if (closed || paused) {
        return;
      }
      paused = true;
      stop();
    }

    void resume() {
      if (closed) {
        return;
      }
      if (paused) {
        paused = false;
        attempts = 0;
        connect();
      } else if (call == null && !retryPending) {
        connect();   // never started: the map was stopped when the style loaded
      }
    }

    void restart() {
      if (closed || paused || !started) {
        return;
      }
      attempts = 0;
      renewed = false;
      connect();
    }

    void close() {
      closed = true;
      stop();
      main.removeCallbacks(drawTask);
    }

    private void stop() {
      generation++;
      main.removeCallbacks(retry);
      retryPending = false;
      Call current = call;
      call = null;
      if (current != null) {
        current.cancel();
      }
    }

    /** Main thread: (re)opens the connection, from the snapshot when one is needed. */
    void connect() {
      stop();
      if (closed || paused || destroyed) {
        return;
      }
      final int gen = generation;
      final boolean snapshot = needsSnapshot;
      final long after = positions.seq;
      final boolean renew = renewed;
      final String base = LiveTracking.getApiUrl() + "/live-tracking/projects/" + encode(project);
      NETWORK.execute(() -> {
        try {
          Map<String, String> headers = headers(renew);
          long seq = after;
          if (snapshot) {
            JsonObject collection = fetchJson(gen, base + "/features", headers);
            JsonElement number = collection.get("maphero:seq");
            seq = number != null && number.isJsonPrimitive() ? number.getAsLong() : 0;
            main.post(() -> {
              if (gen != generation) {
                return;
              }
              positions.reset(collection);
              needsSnapshot = false;
              drawNow();
            });
          }
          stream(gen, base + "/stream?after=" + seq, headers);
        } catch (LiveException failure) {
          main.post(() -> failed(gen, failure));
        } catch (IOException | RuntimeException failure) {
          main.post(() -> failed(gen, new LiveException(0, String.valueOf(failure.getMessage()))));
        }
      });
    }

    @NonNull
    private JsonObject fetchJson(int gen, String url, Map<String, String> headers) throws IOException, LiveException {
      try (Response response = execute(gen, url, headers, "application/geo+json, application/json")) {
        ResponseBody body = response.body();
        JsonElement root = JsonParser.parseString(body == null ? "{}" : body.string());
        if (!root.isJsonObject()) {
          throw new LiveException(0, "Live Tracking answered with something that is not GeoJSON.");
        }
        return root.getAsJsonObject();
      }
    }

    private void stream(int gen, String url, Map<String, String> headers) throws IOException, LiveException {
      try (Response response = execute(gen, url, headers, "text/event-stream")) {
        ResponseBody body = response.body();
        if (body == null) {
          throw new LiveException(0, "Live Tracking sent an empty stream.");
        }
        BufferedSource source = body.source();
        EventStreamParser parser = new EventStreamParser();
        String line;
        while ((line = source.readUtf8Line()) != null) {
          EventStreamParser.Event event = parser.line(line);
          if (event != null) {
            main.post(() -> handle(gen, event));
          }
        }
      }
      // The server ended the stream (a restart, a load balancer): carry on from the last event.
      main.post(() -> {
        if (gen == generation && !closed && !paused) {
          retryPending = true;
          main.postDelayed(retry, 1000);
        }
      });
    }

    @NonNull
    private Response execute(int gen, String url, Map<String, String> headers, String accept)
      throws IOException, LiveException {
      Request.Builder builder = new Request.Builder().url(url).header("Accept", accept)
        .header("Cache-Control", "no-store");
      for (Map.Entry<String, String> header : headers.entrySet()) {
        builder.header(header.getKey(), header.getValue());
      }
      Call next = HTTP.newCall(builder.build());
      main.post(() -> {
        if (gen == generation) {
          call = next;
        } else {
          next.cancel();
        }
      });
      Response response = next.execute();
      if (!response.isSuccessful()) {
        String message = "Live Tracking answered " + response.code() + ".";
        try {
          ResponseBody body = response.body();
          JsonObject error = LiveStyle.object(JsonParser.parseString(body == null ? "" : body.string()));
          String said = error == null ? null : LiveStyle.string(error.get("message"));
          if (said != null && !said.isEmpty()) {
            message = said;
          }
        } catch (RuntimeException notJson) {
          // keep the status line
        }
        long retryAfter = -1;
        String header = response.header("Retry-After");
        if (header != null) {
          try {
            retryAfter = Long.parseLong(header.trim()) * 1000;
          } catch (NumberFormatException ignored) {
            // an HTTP date: use the backoff
          }
        }
        int code = response.code();
        response.close();
        throw new LiveException(code, message, retryAfter);
      }
      return response;
    }

    private void handle(int gen, EventStreamParser.Event event) {
      if (gen != generation || closed) {
        return;
      }
      JsonObject payload;
      try {
        payload = LiveStyle.object(JsonParser.parseString(event.data));
      } catch (RuntimeException unreadable) {
        return;
      }
      if (payload == null) {
        return;
      }
      switch (event.name) {
        case "ready":
          attempts = 0;
          renewed = false;
          reportedFailure = false;
          return;
        case "resync":
          // The server could not cover the gap since our last event: the snapshot is exact.
          needsSnapshot = true;
          connect();
          return;
        default:
          if (positions.apply(event.name, payload)) {
            draw();
          }
      }
    }

    private void failed(int gen, LiveException failure) {
      if (gen != generation || closed || paused) {
        return;
      }
      call = null;
      if (failure.status == 401 && canRenew() && !renewed) {
        renewed = true;   // an expired viewing token: fetch another and try once more at once
        connect();
        return;
      }
      if (!reportedFailure) {
        reportedFailure = true;
        Logger.w(TAG, "Live Tracking project " + project + ": " + failure.getMessage());
        LiveTracking.ErrorListener listener = LiveTracking.errorListener();
        if (listener != null) {
          listener.onLiveTrackingError(project, failure.status,
            failure.getMessage() == null ? "" : failure.getMessage());
        }
      }
      long delay;
      if (failure.status == 401 || failure.status == 403 || failure.status == 404) {
        delay = 5 * 60_000;   // refused: the same credential will get the same answer for a while
      } else if (failure.retryAfterMs > 0) {
        delay = failure.retryAfterMs;
      } else {
        long backoff = Math.min(60_000, 1000L << Math.min(attempts, 6));
        delay = (long) (backoff * (0.75 + Math.random() * 0.5));
      }
      attempts++;
      renewed = false;
      retryPending = true;
      main.postDelayed(retry, delay);
    }

    void draw() {
      if (drawPending) {
        return;
      }
      drawPending = true;
      long wait = Math.max(0, DRAW_INTERVAL_MS - (System.currentTimeMillis() - lastDraw));
      main.postDelayed(drawTask, wait);
    }

    void drawNow() {
      Style current = style;
      if (closed || current == null || !current.isFullyLoaded()) {
        return;
      }
      lastDraw = System.currentTimeMillis();
      drawnStatuses = positions.statuses(lastDraw);
      String json = positions.collection(lastDraw);
      for (String sourceId : sourceIds) {
        Source source = current.getSource(sourceId);
        if (source instanceof GeoJsonSource) {
          ((GeoJsonSource) source).setGeoJson(json);
        }
      }
    }
  }

  private static String encode(String value) {
    try {
      return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
    } catch (java.io.UnsupportedEncodingException impossible) {
      return value;
    }
  }
}
