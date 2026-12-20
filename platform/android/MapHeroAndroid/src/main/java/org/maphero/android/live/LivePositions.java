package org.maphero.android.live;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.TimeZone;
import java.util.Map;

/**
 * The current positions of one Live Tracking project: the newest one per user, kept exact by the event
 * stream. Not thread-safe -- {@link LiveSources} uses it on the main thread only.
 * <p>
 * The same rules as every other MapHero SDK: an event already applied (its {@code seq} is not newer) is
 * ignored, and a position recorded before the one shown never replaces it, so a late point never moves a
 * marker backwards.
 */
final class LivePositions {

  /** A position counts as current for this long after the server received it. */
  static final long ACTIVE_WINDOW_MS = 5 * 60 * 1000;
  /** At or above this speed (m/s) a position is {@code moving}. */
  static final double MOVING_SPEED = 0.5;

  private final Map<String, JsonObject> features = new LinkedHashMap<>();
  long seq;

  int size() {
    return features.size();
  }

  @Nullable
  JsonObject get(@NonNull String userId) {
    return features.get(userId);
  }

  /** Replaces everything with a snapshot ({@code /features}). */
  void reset(@NonNull JsonObject collection) {
    features.clear();
    JsonElement list = collection.get("features");
    if (list != null && list.isJsonArray()) {
      for (JsonElement element : list.getAsJsonArray()) {
        JsonObject feature = LiveStyle.object(element);
        String user = userOf(feature);
        if (user != null) {
          features.put(user, feature);
        }
      }
    }
    JsonElement number = collection.get("maphero:seq");
    seq = number != null && number.isJsonPrimitive() && number.getAsJsonPrimitive().isNumber()
      ? number.getAsLong() : 0;
  }

  /** Applies one stream event. Returns whether anything visible changed. */
  boolean apply(@NonNull String type, @NonNull JsonObject payload) {
    JsonElement number = payload.get("seq");
    if (number != null && number.isJsonPrimitive() && number.getAsJsonPrimitive().isNumber()) {
      long next = number.getAsLong();
      if (next <= seq) {
        return false;   // already applied: a duplicate after a reconnect
      }
      seq = next;
    }
    if ("location.updated".equals(type)) {
      JsonObject feature = LiveStyle.object(payload.get("feature"));
      String user = LiveStyle.string(payload.get("userId"));
      if (user == null) {
        user = userOf(feature);
      }
      if (feature == null || user == null) {
        return false;
      }
      JsonObject current = features.get(user);
      if (current != null && time(current, "recordedAt") > time(feature, "recordedAt")) {
        return false;
      }
      features.put(user, feature);
      return true;
    }
    if ("user.deleted".equals(type)) {
      String user = LiveStyle.string(payload.get("userId"));
      return user != null && features.remove(user) != null;
    }
    return false;
  }

  /**
   * The GeoJSON to draw, with the two derived properties every MapHero SDK adds: {@code status}
   * ("active" when received within {@link #ACTIVE_WINDOW_MS}, else "inactive") and {@code moving}
   * ({@code speed >= 0.5}, only when a speed was reported).
   */
  @NonNull
  String collection(long now) {
    JsonArray out = new JsonArray(features.size());
    for (JsonObject feature : features.values()) {
      JsonObject copy = feature.deepCopy();
      JsonObject properties = LiveStyle.object(copy.get("properties"));
      if (properties == null) {
        properties = new JsonObject();
        copy.add("properties", properties);
      }
      properties.add("status", new JsonPrimitive(active(feature, now) ? "active" : "inactive"));
      JsonElement speed = properties.get("speed");
      if (speed != null && speed.isJsonPrimitive() && speed.getAsJsonPrimitive().isNumber()) {
        properties.add("moving", new JsonPrimitive(speed.getAsDouble() >= MOVING_SPEED));
      }
      out.add(copy);
    }
    JsonObject collection = new JsonObject();
    collection.addProperty("type", "FeatureCollection");
    collection.add("features", out);
    return collection.toString();
  }

  /** A fingerprint of every derived status, to tell whether time alone changed what is drawn. */
  @NonNull
  String statuses(long now) {
    StringBuilder out = new StringBuilder(features.size());
    for (JsonObject feature : features.values()) {
      out.append(active(feature, now) ? '1' : '0');
    }
    return out.toString();
  }

  private static boolean active(@NonNull JsonObject feature, long now) {
    long received = time(feature, "receivedAt");
    if (received == 0) {
      received = time(feature, "recordedAt");
    }
    return received > 0 && now - received <= ACTIVE_WINDOW_MS;
  }

  @Nullable
  private static String userOf(@Nullable JsonObject feature) {
    JsonObject properties = feature == null ? null : LiveStyle.object(feature.get("properties"));
    return properties == null ? null : LiveStyle.string(properties.get("userId"));
  }

  private static long time(@Nullable JsonObject feature, @NonNull String field) {
    JsonObject properties = feature == null ? null : LiveStyle.object(feature.get("properties"));
    String value = properties == null ? null : LiveStyle.string(properties.get(field));
    return value == null ? 0 : parseIso(value);
  }

  /**
   * Milliseconds of an ISO 8601 UTC time as the server writes them ({@code 2026-12-20T10:10:29.516Z},
   * fraction optional, or an offset instead of Z); 0 when it is not one. By hand: minSdk 23 has no
   * java.time.
   */
  static long parseIso(@NonNull String value) {
    try {
      if (value.length() < 20 || value.charAt(4) != '-' || value.charAt(10) != 'T') {
        return 0;
      }
      Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
      calendar.clear();
      calendar.set(Integer.parseInt(value.substring(0, 4)), Integer.parseInt(value.substring(5, 7)) - 1,
        Integer.parseInt(value.substring(8, 10)), Integer.parseInt(value.substring(11, 13)),
        Integer.parseInt(value.substring(14, 16)), Integer.parseInt(value.substring(17, 19)));
      long millis = calendar.getTimeInMillis();
      int i = 19;
      if (i < value.length() && value.charAt(i) == '.') {
        int start = ++i;
        while (i < value.length() && Character.isDigit(value.charAt(i))) {
          i++;
        }
        String fraction = (value.substring(start, i) + "000").substring(0, 3);
        millis += Integer.parseInt(fraction);
      }
      if (i >= value.length()) {
        return 0;
      }
      char zone = value.charAt(i);
      if (zone == 'Z' || zone == 'z') {
        return millis;
      }
      if ((zone == '+' || zone == '-') && value.length() >= i + 6) {
        int minutes = Integer.parseInt(value.substring(i + 1, i + 3)) * 60 + Integer.parseInt(value.substring(i + 4, i + 6));
        return millis - (zone == '+' ? 1 : -1) * minutes * 60_000L;
      }
      return 0;
    } catch (RuntimeException unreadable) {
      return 0;
    }
  }
}
