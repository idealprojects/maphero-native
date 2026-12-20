package org.maphero.android.live;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A line-at-a-time {@code text/event-stream} parser. Feed it each line without its terminator; it returns
 * an event when a blank line completes one.
 */
final class EventStreamParser {

  static final class Event {
    @NonNull final String name;
    @Nullable final String id;
    @NonNull final String data;

    Event(@NonNull String name, @Nullable String id, @NonNull String data) {
      this.name = name;
      this.id = id;
      this.data = data;
    }
  }

  private String event = "";
  private String id;
  private StringBuilder data;

  @Nullable
  Event line(@NonNull String line) {
    if (line.isEmpty()) {
      Event out = data == null ? null : new Event(event.isEmpty() ? "message" : event, id, data.toString());
      event = "";
      data = null;
      return out;
    }
    if (line.startsWith(":")) {
      return null;   // a comment: the server's keep-alive
    }
    int colon = line.indexOf(':');
    String field = colon < 0 ? line : line.substring(0, colon);
    String value = colon < 0 ? "" : line.substring(colon + 1);
    if (value.startsWith(" ")) {
      value = value.substring(1);
    }
    switch (field) {
      case "event":
        event = value;
        break;
      case "data":
        if (data == null) {
          data = new StringBuilder(value);
        } else {
          data.append('\n').append(value);
        }
        break;
      case "id":
        id = value;
        break;
      default:
        break;
    }
    return null;
  }
}
