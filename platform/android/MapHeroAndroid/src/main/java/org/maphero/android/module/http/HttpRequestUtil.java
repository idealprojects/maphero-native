package org.maphero.android.module.http;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import okhttp3.Call;
import okio.Buffer;

/**
 * Utility class for setting OkHttpRequest configurations
 */
public class HttpRequestUtil {

  /**
   * Set the log state of OkHttpRequest. Default value is true.
   * <p>
   * This configuration will outlast the lifecycle of the Map.
   * </p>
   *
   * @param enabled True will enable logging, false will disable
   */
  public static void setLogEnabled(boolean enabled) {
    HttpRequestImpl.enableLog(enabled);
  }

  /**
   * Enable printing of the request url when an error occurred. Default value is false.
   * <p>
   * Requires {@link #setLogEnabled(boolean)} to be activated.
   * </p>
   * <p>
   * This configuration will outlast the lifecycle of the Map.
   * </p>
   *
   * @param enabled True will print urls, false will disable
   */
  public static void setPrintRequestUrlOnFailure(boolean enabled) {
    HttpRequestImpl.enablePrintRequestUrlOnFailure(enabled);
  }

  /**
   * Set the OkHttp Call.Factory used for requesting map resources.
   * <p>
   * This configuration survives across mapView instances.
   * Reset the OkHttpClient to the default by passing null as parameter.
   * </p>
   *
   * @param client the OkHttp Call.Factory, typically OkHttpClient.
   */
  public static void setOkHttpClient(@Nullable Call.Factory client) {
    HttpRequestImpl.setOkHttpClient(client);
  }

  @NonNull
  static String toHumanReadableAscii(String s) {
    for (int i = 0, length = s.length(), c; i < length; i += Character.charCount(c)) {
      c = s.codePointAt(i);
      if (c > '\u001f' && c < '\u007f') {
        continue;
      }

      Buffer buffer = new Buffer();
      buffer.writeUtf8(s, 0, i);
      for (int j = i; j < length; j += Character.charCount(c)) {
        c = s.codePointAt(j);
        buffer.writeUtf8CodePoint(c > '\u001f' && c < '\u007f' ? c : '?');
      }
      return buffer.readUtf8();
    }
    return s;
  }

  /**
   * The headers by which MapHero identifies this application -- the SDK, the package name and the
   * signing certificate -- for requests the SDK makes outside the map renderer (Live Tracking). An API
   * key restricted to Android apps is checked against them. Claimed, not proven: see ApiClientHeaders.
   *
   * @return header name to value; never null
   */
  @NonNull
  public static java.util.Map<String, String> clientIdentityHeaders() {
    java.util.Map<String, String> headers = new java.util.LinkedHashMap<>();
    headers.put(ApiClientHeaders.HEADER_CLIENT, ApiClientHeaders.CLIENT_ANDROID);
    String applicationId = ApiClientHeaders.androidPackage();
    if (applicationId != null) {
      headers.put(ApiClientHeaders.HEADER_ANDROID_PACKAGE, applicationId);
    }
    String certificate = ApiClientHeaders.androidCertSha256();
    if (certificate != null) {
      headers.put(ApiClientHeaders.HEADER_ANDROID_CERT, certificate);
    }
    return headers;
  }
}
