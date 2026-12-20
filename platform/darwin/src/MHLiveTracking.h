#import <Foundation/Foundation.h>

#import "MHFoundation.h"

NS_ASSUME_NONNULL_BEGIN

/**
 Called with a viewing token (`mh_lv_…`), or nil when none can be had now (it is asked for again later).
 */
typedef void (^MHLiveTrackingTokenCompletion)(NSString *_Nullable token);

/**
 Fetches a viewing token from your own server and calls `completion` with it, on any thread.
 */
typedef void (^MHLiveTrackingTokenProvider)(MHLiveTrackingTokenCompletion completion);

/**
 Told when a live source cannot show its project: once per failure, on the main thread. `status` is the
 HTTP status (401, 403, 404, 429, 5xx), or 0 for a network failure.
 */
typedef void (^MHLiveTrackingErrorHandler)(NSString *project, NSInteger status, NSString *message);

/**
 How maps read positions for the Live Tracking (`"type": "live"`) sources of their styles.

 With nothing set, a map uses ``MHSettings/apiKey``. That publishable key then needs the "Read locations"
 Live Tracking permission and the project linked to it. For an app that should not carry such a key, give
 a viewing token that your own server mints with a secret key: ``viewingToken``, or a ``tokenProvider``
 that fetches one and is asked again when it expires or is refused.

 Every setting applies to every map, and changing one reconnects the maps that show live sources.
 */
MH_EXPORT
@interface MHLiveTracking : NSObject

/** The Live Tracking API host, `https://api.maphero.io` unless set. */
@property (class, nonatomic, copy, null_resettable) NSURL *apiURL;

/** A viewing token for every map to read with. Nil goes back to the provider, or the API key. */
@property (class, nonatomic, copy, nullable) NSString *viewingToken;

/** Where maps get viewing tokens from. Nil goes back to the API key. */
@property (class, nonatomic, copy, nullable) MHLiveTrackingTokenProvider tokenProvider;

@property (class, nonatomic, copy, nullable) MHLiveTrackingErrorHandler errorHandler;

- (instancetype)init NS_UNAVAILABLE;

@end

/**
 The Live Tracking sources of one map's style. They fill themselves -- from the project's current
 positions, then its event stream -- and follow the map through style changes, the app going to the
 background and back, and dropped connections.

 A live source is drawn as a GeoJSON source (``MHShapeSource``) of the same identifier, so every layer of
 the style that reads it, and every layer added on it, draws the positions.
 */
MH_EXPORT
@interface MHLiveSources : NSObject

/** The live sources of the current style: source identifier -> project id. */
@property (nonatomic, readonly) NSDictionary<NSString *, NSString *> *sources;

/**
 Shows a Live Tracking project in a GeoJSON source of the current style, created when the style has no
 source with this identifier. Call it once the style has loaded.
 */
- (void)addSourceWithIdentifier:(NSString *)identifier project:(NSString *)project;

/** Stops filling a source. The source itself stays in the style until removed from it. */
- (void)removeSourceWithIdentifier:(NSString *)identifier;

- (instancetype)init NS_UNAVAILABLE;

@end

NS_ASSUME_NONNULL_END
