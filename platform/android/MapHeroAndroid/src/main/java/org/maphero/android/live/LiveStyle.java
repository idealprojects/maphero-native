package org.maphero.android.live;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Finds the Live Tracking sources of a style.
 * <p>
 * A MapHero style declares one as {@code "drivers": {"type": "live", "project": "<project id>"}}. The
 * renderer does not know that type and skips the source, so the map adds an empty GeoJSON source with the
 * same id in its place and keeps it filled (see {@link LiveSources}); every layer of the style that reads
 * the source then draws the positions as it would any GeoJSON.
 * <p>
 * The server's legacy form of the same style -- sent to SDKs that do not ask for live sources, and which
 * may still be in the ambient cache from an older version of the app -- has the empty GeoJSON source
 * already and records each project in {@code metadata["maphero:live"]}. Both forms are recognised.
 */
public final class LiveStyle {

  /** The request header with which this SDK asks for live sources as they are. */
  public static final String CAPABILITY_HEADER = "X-MapHero-Style-Capabilities";
  public static final String CAPABILITY = "live";
  static final String TYPE = "live";
  static final String METADATA_KEY = "maphero:live";

  private LiveStyle() {
  }

  /**
   * The live sources of a style: source id -> project id, in the style's order. Empty for a style with
   * none, or one that cannot be read.
   */
  @NonNull
  public static Map<String, String> liveSources(@Nullable String styleJson) {
    Map<String, String> live = new LinkedHashMap<>();
    if (styleJson == null || styleJson.indexOf("live") < 0) {
      return live;   // cheap: every style with a live source names the word
    }
    JsonObject style;
    try {
      JsonElement root = JsonParser.parseString(styleJson);
      if (!root.isJsonObject()) {
        return live;
      }
      style = root.getAsJsonObject();
    } catch (RuntimeException unreadable) {
      return live;
    }
    JsonObject sources = object(style.get("sources"));
    if (sources != null) {
      for (Map.Entry<String, JsonElement> entry : sources.entrySet()) {
        JsonObject source = object(entry.getValue());
        if (source == null || !TYPE.equals(string(source.get("type")))) {
          continue;
        }
        String project = string(source.get("project"));
        if (project != null && !project.isEmpty()) {
          live.put(entry.getKey(), project);
        }
      }
    }
    JsonObject metadata = object(style.get("metadata"));
    JsonObject recorded = metadata == null ? null : object(metadata.get(METADATA_KEY));
    if (recorded != null && sources != null) {
      for (Map.Entry<String, JsonElement> entry : recorded.entrySet()) {
        String project = string(entry.getValue());
        JsonObject source = object(sources.get(entry.getKey()));
        if (project == null || project.isEmpty() || live.containsKey(entry.getKey())) {
          continue;
        }
        if (source != null && "geojson".equals(string(source.get("type")))) {
          live.put(entry.getKey(), project);
        }
      }
    }
    return live;
  }

  @Nullable
  static JsonObject object(@Nullable JsonElement element) {
    return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
  }

  @Nullable
  static String string(@Nullable JsonElement element) {
    return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
      ? element.getAsString() : null;
  }
}
