package org.maphero.android.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

public class LiveTrackingLogicTest {

  private static final String PROJECT = "6b2790a1b2f60710b010176a";

  private static JsonObject json(String text) {
    return JsonParser.parseString(text.replace('\'', '"')).getAsJsonObject();
  }

  private static String feature(String user, String recordedAt, double lng, String extra) {
    return "{'type':'Feature','id':1,'geometry':{'type':'Point','coordinates':[" + lng + ",31.9]},"
      + "'properties':{'userId':'" + user + "','recordedAt':'" + recordedAt + "','receivedAt':'" + recordedAt + "'"
      + extra + "}}";
  }

  @Test
  public void liveSourcesAreFoundInTheExtendedForm() {
    Map<String, String> live = LiveStyle.liveSources(("{'version':8,'sources':{"
      + "'base':{'type':'vector','url':'https://x'},"
      + "'drivers':{'type':'live','project':'" + PROJECT + "'},"
      + "'vans':{'type':'live','project':'p2'},"
      + "'broken':{'type':'live'}},'layers':[]}").replace('\'', '"'));
    Map<String, String> expected = new LinkedHashMap<>();
    expected.put("drivers", PROJECT);
    expected.put("vans", "p2");
    assertEquals(expected, live);
  }

  @Test
  public void liveSourcesAreFoundInTheLegacyFormTheServerSendsOlderSdks() {
    Map<String, String> live = LiveStyle.liveSources(("{'version':8,'metadata':{'maphero:live':{'drivers':'" + PROJECT
      + "','gone':'p9'}},'sources':{'drivers':{'type':'geojson','data':{'type':'FeatureCollection','features':[]}}},"
      + "'layers':[]}").replace('\'', '"'));
    assertEquals(1, live.size());
    assertEquals(PROJECT, live.get("drivers"));
  }

  @Test
  public void aStyleWithNoLiveSourceOrUnreadableJsonHasNone() {
    assertTrue(LiveStyle.liveSources("{\"version\":8,\"sources\":{},\"layers\":[]}").isEmpty());
    assertTrue(LiveStyle.liveSources("not json, but live").isEmpty());
    assertTrue(LiveStyle.liveSources(null).isEmpty());
  }

  @Test
  public void eventStreamLinesBecomeEvents() {
    EventStreamParser parser = new EventStreamParser();
    assertNull(parser.line(":keep-alive"));
    assertNull(parser.line(""));
    assertNull(parser.line("id: 7"));
    assertNull(parser.line("event: location.updated"));
    assertNull(parser.line("data: {\"seq\":7}"));
    EventStreamParser.Event event = parser.line("");
    assertEquals("location.updated", event.name);
    assertEquals("7", event.id);
    assertEquals("{\"seq\":7}", event.data);
    assertNull(parser.line("data: a"));
    assertNull(parser.line("data: b"));
    EventStreamParser.Event joined = parser.line("");
    assertEquals("message", joined.name);
    assertEquals("a\nb", joined.data);
  }

  @Test
  public void snapshotUpdatesDeletionsAndDuplicates() {
    LivePositions positions = new LivePositions();
    positions.reset(json("{'type':'FeatureCollection','maphero:seq':10,'features':["
      + feature("u1", "2026-12-20T10:00:00Z", 35.2, "") + "," + feature("u2", "2026-12-20T10:00:00Z", 35.2, "") + "]}"));
    assertEquals(10, positions.seq);
    assertFalse(positions.apply("location.updated",
      json("{'seq':9,'userId':'u1','feature':" + feature("u1", "2026-12-20T10:05:00Z", 35.3, "") + "}")));
    assertTrue(positions.apply("location.updated",
      json("{'seq':11,'userId':'u3','feature':" + feature("u3", "2026-12-20T10:01:00Z", 35.3, "") + "}")));
    assertFalse(positions.apply("location.updated",
      json("{'seq':11,'userId':'u3','feature':" + feature("u3", "2026-12-20T10:09:00Z", 35.4, "") + "}")));
    assertTrue(positions.apply("user.deleted", json("{'seq':12,'userId':'u2'}")));
    assertEquals(2, positions.size());
    assertNull(positions.get("u2"));
  }

  @Test
  public void aDelayedOlderPointNeverMovesAMarkerBackwards() {
    LivePositions positions = new LivePositions();
    positions.reset(json("{'maphero:seq':1,'features':[" + feature("u1", "2026-12-20T10:05:00.250Z", 35.5, "") + "]}"));
    assertFalse(positions.apply("location.updated",
      json("{'seq':2,'userId':'u1','feature':" + feature("u1", "2026-12-20T10:01:00Z", 35.1, "") + "}")));
    assertEquals(35.5, positions.get("u1").getAsJsonObject("geometry").getAsJsonArray("coordinates").get(0).getAsDouble(), 0);
    assertEquals(2, positions.seq);
  }

  @Test
  public void statusAndMovingAreDerivedTheSameWayAsOnEveryPlatform() {
    long now = LivePositions.parseIso("2026-12-20T10:10:00Z");
    LivePositions positions = new LivePositions();
    positions.reset(json("{'features':["
      + feature("fresh", "2026-12-20T10:09:00Z", 35.2, ",'speed':4") + ","
      + feature("still", "2026-12-20T10:09:00Z", 35.2, ",'speed':0.2") + ","
      + feature("old", "2026-12-20T10:04:59Z", 35.2, "") + "]}"));
    JsonObject drawn = json(positions.collection(now));
    Map<String, String> status = new LinkedHashMap<>();
    Map<String, String> moving = new LinkedHashMap<>();
    drawn.getAsJsonArray("features").forEach(element -> {
      JsonObject properties = element.getAsJsonObject().getAsJsonObject("properties");
      status.put(properties.get("userId").getAsString(), properties.get("status").getAsString());
      moving.put(properties.get("userId").getAsString(),
        properties.has("moving") ? properties.get("moving").getAsString() : null);
    });
    assertEquals("active", status.get("fresh"));
    assertEquals("active", status.get("still"));
    assertEquals("inactive", status.get("old"));
    assertEquals("true", moving.get("fresh"));
    assertEquals("false", moving.get("still"));
    assertNull(moving.get("old"));
    assertEquals("110", positions.statuses(now));
  }

  @Test
  public void isoTimesAsTheServerWritesThem() {
    assertEquals(1797761400000L, LivePositions.parseIso("2026-12-20T10:10:00Z"));
    assertEquals(1797761400516L, LivePositions.parseIso("2026-12-20T10:10:00.516Z"));
    assertEquals(1797761400516L, LivePositions.parseIso("2026-12-20T10:10:00.516123Z"));
    assertEquals(1797761400000L, LivePositions.parseIso("2026-12-20T12:10:00+02:00"));
    assertEquals(0, LivePositions.parseIso("yesterday"));
  }
}
