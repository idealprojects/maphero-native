#import "MHLiveTracking.h"

@class MHStyle;

NS_ASSUME_NONNULL_BEGIN

/** The request header with which the SDK asks for a style's live sources as they are. */
FOUNDATION_EXTERN NSString * const MHLiveStyleCapabilityHeader;
FOUNDATION_EXTERN NSString * const MHLiveStyleCapability;

@interface MHLiveSources (Private)

- (instancetype)initPrivate;

/** The map finished loading a style. */
- (void)styleDidFinishLoading:(MHStyle *)style;

/** The app went to the background: close the connections, keep the positions. */
- (void)pause;

/** The app came back: reconnect from where it stopped. */
- (void)resume;

/** The map is going away. */
- (void)close;

@end

/** The live sources of a style JSON: source id -> project id. Both the extended and the legacy form. */
FOUNDATION_EXTERN NSDictionary<NSString *, NSString *> *MHLiveSourcesInStyleJSON(NSString *_Nullable json);

/** Milliseconds since 1970 of an ISO 8601 time as the server writes it, or 0. */
FOUNDATION_EXTERN double MHLiveParseISOTime(NSString *_Nullable value);

NS_ASSUME_NONNULL_END
