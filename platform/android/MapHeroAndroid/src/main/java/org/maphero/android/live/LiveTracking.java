package org.maphero.android.live;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * How maps read positions for the Live Tracking ({@code "type": "live"}) sources of their styles.
 * <p>
 * With nothing set, a map uses the API key given to {@code MapHero.getInstance(context, apiKey, ...)}.
 * That publishable key then needs the "Read locations" Live Tracking permission and the project linked to
 * it. For an app that should not carry such a key, give a viewing token ({@code mh_lv_...}) that your own
 * server mints with a secret key: {@link #setViewingToken(String)}, or a {@link TokenProvider} that
 * fetches one and is asked again when it expires or is refused.
 *
 * <pre>
 * LiveTracking.setTokenProvider(() -&gt; myServer.fetchLiveTrackingToken());   // on a worker thread
 * </pre>
 * Every setting applies to every map, and changing one reconnects the maps that show live sources.
 */
public final class LiveTracking {

  /** Fetches a viewing token. Called on a background thread; may block on the network. */
  public interface TokenProvider {
    /**
     * @return a viewing token ({@code mh_lv_...}), or null when none can be had now (it is asked again
     * later)
     */
    @Nullable
    @WorkerThread
    String fetchToken() throws Exception;
  }

  /** Told when a live source cannot show its project. Called on the main thread, once per failure. */
  public interface ErrorListener {
    /**
     * @param project the project id
     * @param status  the HTTP status (401, 403, 404, 429, 5xx), or 0 for a network failure
     * @param message what the server said, or the network error
     */
    void onLiveTrackingError(@NonNull String project, int status, @NonNull String message);
  }

  private static final String DEFAULT_API_URL = "https://api.maphero.io";

  private static volatile String apiUrl = DEFAULT_API_URL;
  private static volatile String viewingToken;
  private static volatile TokenProvider tokenProvider;
  private static volatile ErrorListener errorListener;
  private static final Set<LiveSources> MAPS = Collections.newSetFromMap(new WeakHashMap<>());

  private LiveTracking() {
  }

  /** The Live Tracking API host, {@code https://api.maphero.io} unless set. */
  @NonNull
  public static String getApiUrl() {
    return apiUrl;
  }

  /** Points live sources at another host -- a staging environment, or a proxy of your own. */
  public static void setApiUrl(@Nullable String url) {
    String value = url == null || url.trim().isEmpty() ? DEFAULT_API_URL : url.trim();
    while (value.endsWith("/")) {
      value = value.substring(0, value.length() - 1);
    }
    apiUrl = value;
    reconnectAll();
  }

  /** A viewing token for every map to read with. Null goes back to the provider, or the API key. */
  public static void setViewingToken(@Nullable String token) {
    viewingToken = token == null || token.isEmpty() ? null : token;
    reconnectAll();
  }

  /** Where maps get viewing tokens from. Null goes back to the API key. */
  public static void setTokenProvider(@Nullable TokenProvider provider) {
    tokenProvider = provider;
    reconnectAll();
  }

  public static void setErrorListener(@Nullable ErrorListener listener) {
    errorListener = listener;
  }

  @Nullable
  static String viewingToken() {
    return viewingToken;
  }

  @Nullable
  static TokenProvider tokenProvider() {
    return tokenProvider;
  }

  @Nullable
  static ErrorListener errorListener() {
    return errorListener;
  }

  static void register(@NonNull LiveSources map) {
    synchronized (MAPS) {
      MAPS.add(map);
    }
  }

  static void unregister(@NonNull LiveSources map) {
    synchronized (MAPS) {
      MAPS.remove(map);
    }
  }

  private static void reconnectAll() {
    LiveSources[] maps;
    synchronized (MAPS) {
      maps = MAPS.toArray(new LiveSources[0]);
    }
    for (LiveSources map : maps) {
      map.credentialsChanged();
    }
  }
}
