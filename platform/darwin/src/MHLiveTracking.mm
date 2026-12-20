#import "MHLiveTracking_Private.h"

#import "MHSettings.h"
#import "MHShapeSource_Private.h"
#import "MHStyle_Private.h"
#import "MHSource_Private.h"

#include <mbgl/style/conversion/geojson.hpp>
#include <mbgl/style/style.hpp>
#include <mbgl/style/sources/geojson_source.hpp>

/*
 Live Tracking style sources (see MHLiveTracking.h).

 A style declares one as `"drivers": {"type": "live", "project": "<id>"}`. The renderer does not know that
 type and skips the source; the map adds an empty GeoJSON source of the same identifier in its place, and
 this file keeps it filled: the project's current positions (`/live-tracking/projects/{id}/features`),
 then its event stream from exactly that point. The rules are the same on every MapHero SDK: an event not
 newer than the last one applied is a duplicate, a position recorded before the one shown never replaces
 it, and two properties are derived -- `status` ("active" within 5 minutes of being received) and
 `moving` (`speed >= 0.5`, only when a speed was reported).

 Everything here runs on the main thread; NSURLSession delivers to the main queue.
 */

NSString * const MHLiveStyleCapabilityHeader = @"X-MapHero-Style-Capabilities";
NSString * const MHLiveStyleCapability = @"live";

static NSString * const MHLiveDefaultAPIURL = @"https://api.maphero.io";
static const NSTimeInterval MHLiveActiveWindow = 5 * 60;
static const double MHLiveMovingSpeed = 0.5;
static const NSTimeInterval MHLiveDrawInterval = 0.25;
static const NSTimeInterval MHLiveStatusTick = 30;

#pragma mark - settings

static NSURL *gLiveAPIURL;
static NSString *gLiveViewingToken;
static MHLiveTrackingTokenProvider gLiveTokenProvider;
static MHLiveTrackingErrorHandler gLiveErrorHandler;

static NSHashTable<MHLiveSources *> *MHLiveAllMaps(void) {
    static NSHashTable *maps;
    static dispatch_once_t once;
    dispatch_once(&once, ^{ maps = [NSHashTable weakObjectsHashTable]; });
    return maps;
}

@interface MHLiveSources ()
- (void)credentialsChanged;
@end

static void MHLiveReconnectAll(void) {
    dispatch_async(dispatch_get_main_queue(), ^{
        for (MHLiveSources *map in MHLiveAllMaps().allObjects) {
            [map credentialsChanged];
        }
    });
}

@implementation MHLiveTracking

+ (NSURL *)apiURL {
    @synchronized (self) {
        return gLiveAPIURL ?: [NSURL URLWithString:MHLiveDefaultAPIURL];
    }
}

+ (void)setApiURL:(NSURL *)apiURL {
    @synchronized (self) {
        gLiveAPIURL = [apiURL copy];
    }
    MHLiveReconnectAll();
}

+ (NSString *)viewingToken {
    @synchronized (self) {
        return gLiveViewingToken;
    }
}

+ (void)setViewingToken:(NSString *)viewingToken {
    @synchronized (self) {
        gLiveViewingToken = viewingToken.length ? [viewingToken copy] : nil;
    }
    MHLiveReconnectAll();
}

+ (MHLiveTrackingTokenProvider)tokenProvider {
    @synchronized (self) {
        return gLiveTokenProvider;
    }
}

+ (void)setTokenProvider:(MHLiveTrackingTokenProvider)tokenProvider {
    @synchronized (self) {
        gLiveTokenProvider = [tokenProvider copy];
    }
    MHLiveReconnectAll();
}

+ (MHLiveTrackingErrorHandler)errorHandler {
    @synchronized (self) {
        return gLiveErrorHandler;
    }
}

+ (void)setErrorHandler:(MHLiveTrackingErrorHandler)errorHandler {
    @synchronized (self) {
        gLiveErrorHandler = [errorHandler copy];
    }
}

@end

#pragma mark - pure helpers

static NSDictionary *MHLiveObject(id value) {
    return [value isKindOfClass:[NSDictionary class]] ? value : nil;
}

static NSString *MHLiveString(id value) {
    return [value isKindOfClass:[NSString class]] ? value : nil;
}

NSDictionary<NSString *, NSString *> *MHLiveSourcesInStyleJSON(NSString *json) {
    NSMutableDictionary<NSString *, NSString *> *live = [NSMutableDictionary dictionary];
    if (json.length == 0 || [json rangeOfString:@"live"].location == NSNotFound) {
        return live;
    }
    NSData *data = [json dataUsingEncoding:NSUTF8StringEncoding];
    NSDictionary *style = MHLiveObject(data ? [NSJSONSerialization JSONObjectWithData:data options:0 error:nil] : nil);
    NSDictionary *sources = MHLiveObject(style[@"sources"]);
    for (NSString *identifier in sources) {
        NSDictionary *source = MHLiveObject(sources[identifier]);
        NSString *project = MHLiveString(source[@"project"]);
        if ([MHLiveString(source[@"type"]) isEqualToString:@"live"] && project.length) {
            live[identifier] = project;
        }
    }
    NSDictionary *recorded = MHLiveObject(MHLiveObject(style[@"metadata"])[@"maphero:live"]);
    for (NSString *identifier in recorded) {
        NSString *project = MHLiveString(recorded[identifier]);
        NSDictionary *source = MHLiveObject(sources[identifier]);
        if (project.length && !live[identifier] && [MHLiveString(source[@"type"]) isEqualToString:@"geojson"]) {
            live[identifier] = project;
        }
    }
    return live;
}

double MHLiveParseISOTime(NSString *value) {
    if (![value isKindOfClass:[NSString class]] || value.length < 20) {
        return 0;
    }
    static NSISO8601DateFormatter *plain, *fractional;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        plain = [[NSISO8601DateFormatter alloc] init];
        fractional = [[NSISO8601DateFormatter alloc] init];
        fractional.formatOptions = NSISO8601DateFormatWithInternetDateTime | NSISO8601DateFormatWithFractionalSeconds;
    });
    NSDate *date = [fractional dateFromString:value] ?: [plain dateFromString:value];
    return date ? date.timeIntervalSince1970 * 1000.0 : 0;
}

#pragma mark - one project's positions

@interface MHLivePositions : NSObject
@property (nonatomic) long long seq;
@property (nonatomic, readonly) NSMutableDictionary<NSString *, NSDictionary *> *features;
@property (nonatomic, readonly) NSMutableArray<NSString *> *order;
@end

@implementation MHLivePositions

- (instancetype)init {
    if (self = [super init]) {
        _features = [NSMutableDictionary dictionary];
        _order = [NSMutableArray array];
    }
    return self;
}

static NSString *MHLiveUser(NSDictionary *feature) {
    return MHLiveString(MHLiveObject(feature[@"properties"])[@"userId"]);
}

static double MHLiveTime(NSDictionary *feature, NSString *field) {
    return MHLiveParseISOTime(MHLiveString(MHLiveObject(feature[@"properties"])[field]));
}

- (void)put:(NSDictionary *)feature user:(NSString *)user {
    if (!self.features[user]) {
        [self.order addObject:user];
    }
    self.features[user] = feature;
}

- (void)reset:(NSDictionary *)collection {
    [self.features removeAllObjects];
    [self.order removeAllObjects];
    NSArray *list = [collection[@"features"] isKindOfClass:[NSArray class]] ? collection[@"features"] : @[];
    for (id element in list) {
        NSDictionary *feature = MHLiveObject(element);
        NSString *user = MHLiveUser(feature);
        if (user) {
            [self put:feature user:user];
        }
    }
    id seq = collection[@"maphero:seq"];
    self.seq = [seq isKindOfClass:[NSNumber class]] ? [seq longLongValue] : 0;
}

- (BOOL)apply:(NSString *)type payload:(NSDictionary *)payload {
    id seq = payload[@"seq"];
    if ([seq isKindOfClass:[NSNumber class]]) {
        if ([seq longLongValue] <= self.seq) {
            return NO;   // already applied: a duplicate after a reconnect
        }
        self.seq = [seq longLongValue];
    }
    if ([type isEqualToString:@"location.updated"]) {
        NSDictionary *feature = MHLiveObject(payload[@"feature"]);
        NSString *user = MHLiveString(payload[@"userId"]) ?: MHLiveUser(feature);
        if (!feature || !user) {
            return NO;
        }
        NSDictionary *current = self.features[user];
        if (current && MHLiveTime(current, @"recordedAt") > MHLiveTime(feature, @"recordedAt")) {
            return NO;   // a late point never moves a marker backwards
        }
        [self put:feature user:user];
        return YES;
    }
    if ([type isEqualToString:@"user.deleted"]) {
        NSString *user = MHLiveString(payload[@"userId"]);
        if (user && self.features[user]) {
            [self.features removeObjectForKey:user];
            [self.order removeObject:user];
            return YES;
        }
    }
    return NO;
}

static BOOL MHLiveActive(NSDictionary *feature, double now) {
    double received = MHLiveTime(feature, @"receivedAt") ?: MHLiveTime(feature, @"recordedAt");
    return received > 0 && now - received <= MHLiveActiveWindow * 1000.0;
}

- (NSString *)statuses:(double)now {
    NSMutableString *out = [NSMutableString stringWithCapacity:self.order.count];
    for (NSString *user in self.order) {
        [out appendString:MHLiveActive(self.features[user], now) ? @"1" : @"0"];
    }
    return out;
}

- (NSData *)collection:(double)now {
    NSMutableArray *features = [NSMutableArray arrayWithCapacity:self.order.count];
    for (NSString *user in self.order) {
        NSDictionary *feature = self.features[user];
        NSMutableDictionary *copy = [feature mutableCopy];
        NSMutableDictionary *properties = [MHLiveObject(feature[@"properties"]) mutableCopy] ?: [NSMutableDictionary dictionary];
        properties[@"status"] = MHLiveActive(feature, now) ? @"active" : @"inactive";
        id speed = properties[@"speed"];
        if ([speed isKindOfClass:[NSNumber class]] && CFGetTypeID((__bridge CFTypeRef)speed) != CFBooleanGetTypeID()) {
            properties[@"moving"] = @([speed doubleValue] >= MHLiveMovingSpeed);
        }
        copy[@"properties"] = properties;
        [features addObject:copy];
    }
    return [NSJSONSerialization dataWithJSONObject:@{@"type": @"FeatureCollection", @"features": features}
                                           options:0 error:nil] ?: [NSData data];
}

@end

#pragma mark - one project's connection

@class MHLiveFeed;

@interface MHLiveSources ()
@property (nonatomic, weak) MHStyle *style;
@property (nonatomic) NSDictionary<NSString *, NSString *> *fromStyle;
@property (nonatomic) NSMutableDictionary<NSString *, NSString *> *runtime;
@property (nonatomic) NSMutableDictionary<NSString *, MHLiveFeed *> *feeds;
@property (nonatomic) BOOL paused;
@property (nonatomic) BOOL closed;
@property (nonatomic, copy) NSString *providedToken;
@property (nonatomic) NSTimer *statusTimer;
- (void)headers:(BOOL)renew completion:(void (^)(NSDictionary *headers, NSInteger status, NSString *error))completion;
- (void)drawFeed:(MHLiveFeed *)feed;
@end

@interface MHLiveFeed : NSObject <NSURLSessionDataDelegate>
@property (nonatomic, weak) MHLiveSources *owner;
@property (nonatomic, copy) NSString *project;
@property (nonatomic) NSMutableOrderedSet<NSString *> *sourceIds;
@property (nonatomic) MHLivePositions *positions;
@property (nonatomic, copy) NSString *drawnStatuses;
@end

@implementation MHLiveFeed {
    NSURLSession *_session;
    NSURLSessionDataTask *_stream;
    NSUInteger _generation;
    BOOL _closed, _paused, _needsSnapshot, _reportedFailure, _renewed, _drawPending, _retryPending;
    NSUInteger _attempts;
    NSTimeInterval _lastDraw;
    NSMutableData *_buffer;
    NSString *_event, *_data;
    NSInteger _status;
    NSMutableData *_errorBody;
    long long _retryAfterMs;
}

- (instancetype)initWithOwner:(MHLiveSources *)owner project:(NSString *)project {
    if (self = [super init]) {
        _owner = owner;
        _project = [project copy];
        _sourceIds = [NSMutableOrderedSet orderedSet];
        _positions = [[MHLivePositions alloc] init];
        _needsSnapshot = YES;
        _drawnStatuses = @"";
        NSURLSessionConfiguration *configuration = [NSURLSessionConfiguration ephemeralSessionConfiguration];
        configuration.timeoutIntervalForRequest = 45;   // the server writes a keep-alive every 15 s
        configuration.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData;
        _session = [NSURLSession sessionWithConfiguration:configuration delegate:self delegateQueue:NSOperationQueue.mainQueue];
    }
    return self;
}

- (void)start {
    _closed = NO;
    _paused = NO;
    [self connect];
}

- (void)pause {
    if (_closed || _paused) return;
    _paused = YES;
    [self stop];
}

- (void)resume {
    if (_closed) return;
    if (_paused) {
        _paused = NO;
        _attempts = 0;
        [self connect];
    } else if (!_stream && !_retryPending) {
        [self connect];
    }
}

- (void)restart {
    if (_closed || _paused) return;
    _attempts = 0;
    _renewed = NO;
    [self connect];
}

- (void)close {
    _closed = YES;
    [self stop];
    [_session invalidateAndCancel];   // the session retains its delegate until invalidated
}

- (void)stop {
    _generation++;
    _retryPending = NO;
    [_stream cancel];
    _stream = nil;
}

- (NSURL *)url:(NSString *)suffix {
    NSString *base = MHLiveTracking.apiURL.absoluteString;
    while ([base hasSuffix:@"/"]) base = [base substringToIndex:base.length - 1];
    NSString *project = [self.project stringByAddingPercentEncodingWithAllowedCharacters:NSCharacterSet.URLPathAllowedCharacterSet];
    return [NSURL URLWithString:[NSString stringWithFormat:@"%@/live-tracking/projects/%@%@", base, project, suffix]];
}

- (void)connect {
    [self stop];
    if (_closed || _paused) return;
    NSUInteger generation = _generation;
    BOOL renew = _renewed;
    __weak MHLiveFeed *weakSelf = self;
    [self.owner headers:renew completion:^(NSDictionary *headers, NSInteger status, NSString *error) {
        MHLiveFeed *feed = weakSelf;
        if (!feed || generation != feed->_generation) return;
        if (!headers) {
            [feed failed:generation status:status message:error retryAfter:-1];
            return;
        }
        if (feed->_needsSnapshot) {
            [feed snapshot:generation headers:headers];
        } else {
            [feed openStream:generation headers:headers];
        }
    }];
}

- (NSMutableURLRequest *)request:(NSURL *)url headers:(NSDictionary *)headers accept:(NSString *)accept {
    NSMutableURLRequest *request = [NSMutableURLRequest requestWithURL:url];
    [headers enumerateKeysAndObjectsUsingBlock:^(NSString *name, NSString *value, BOOL *stop) {
        [request setValue:value forHTTPHeaderField:name];
    }];
    [request setValue:accept forHTTPHeaderField:@"Accept"];
    [request setValue:@"no-store" forHTTPHeaderField:@"Cache-Control"];
    return request;
}

- (void)snapshot:(NSUInteger)generation headers:(NSDictionary *)headers {
    NSURLRequest *request = [self request:[self url:@"/features"] headers:headers accept:@"application/geo+json, application/json"];
    __weak MHLiveFeed *weakSelf = self;
    NSURLSessionDataTask *task = [_session dataTaskWithRequest:request
                                             completionHandler:^(NSData *data, NSURLResponse *response, NSError *error) {
        MHLiveFeed *feed = weakSelf;
        if (!feed || generation != feed->_generation) return;
        NSInteger code = [response isKindOfClass:[NSHTTPURLResponse class]] ? ((NSHTTPURLResponse *)response).statusCode : 0;
        if (error || code != 200) {
            [feed failed:generation status:error ? 0 : code
                 message:error ? error.localizedDescription : [MHLiveFeed messageIn:data status:code]
              retryAfter:[MHLiveFeed retryAfter:response]];
            return;
        }
        NSDictionary *collection = MHLiveObject([NSJSONSerialization JSONObjectWithData:data options:0 error:nil]);
        if (!collection) {
            [feed failed:generation status:0 message:@"Live Tracking answered with something that is not GeoJSON." retryAfter:-1];
            return;
        }
        [feed.positions reset:collection];
        feed->_needsSnapshot = NO;
        [feed drawNow];
        [feed openStream:generation headers:headers];
    }];
    _stream = task;
    [task resume];
}

- (void)openStream:(NSUInteger)generation headers:(NSDictionary *)headers {
    NSString *suffix = [NSString stringWithFormat:@"/stream?after=%lld", self.positions.seq];
    NSMutableURLRequest *request = [self request:[self url:suffix] headers:headers accept:@"text/event-stream"];
    _buffer = [NSMutableData data];
    _event = nil;
    _data = nil;
    _status = 0;
    _errorBody = nil;
    _stream = [_session dataTaskWithRequest:request];
    _stream.taskDescription = [NSString stringWithFormat:@"%lu", (unsigned long)generation];
    [_stream resume];
}

+ (NSString *)messageIn:(NSData *)data status:(NSInteger)status {
    NSDictionary *body = data.length ? MHLiveObject([NSJSONSerialization JSONObjectWithData:data options:0 error:nil]) : nil;
    NSString *message = MHLiveString(body[@"message"]);
    return message.length ? message : [NSString stringWithFormat:@"Live Tracking answered %ld.", (long)status];
}

+ (long long)retryAfter:(NSURLResponse *)response {
    if (![response isKindOfClass:[NSHTTPURLResponse class]]) return -1;
    NSString *value = ((NSHTTPURLResponse *)response).allHeaderFields[@"Retry-After"];
    long long seconds = value.longLongValue;
    return seconds > 0 ? seconds * 1000 : -1;
}

- (BOOL)current:(NSURLSessionTask *)task {
    return task == _stream && [task.taskDescription isEqualToString:[NSString stringWithFormat:@"%lu", (unsigned long)_generation]];
}

#pragma mark NSURLSessionDataDelegate (the stream)

- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)dataTask
didReceiveResponse:(NSURLResponse *)response completionHandler:(void (^)(NSURLSessionResponseDisposition))completionHandler {
    if ([self current:dataTask]) {
        _status = [response isKindOfClass:[NSHTTPURLResponse class]] ? ((NSHTTPURLResponse *)response).statusCode : 0;
        _retryAfterMs = [MHLiveFeed retryAfter:response];
        if (_status != 200) _errorBody = [NSMutableData data];
    }
    completionHandler(NSURLSessionResponseAllow);
}

- (void)URLSession:(NSURLSession *)session dataTask:(NSURLSessionDataTask *)dataTask didReceiveData:(NSData *)data {
    if (![self current:dataTask]) return;
    if (_errorBody) {
        [_errorBody appendData:data];
        return;
    }
    [_buffer appendData:data];
    const char *bytes = (const char *)_buffer.bytes;
    NSUInteger length = _buffer.length, start = 0;
    NSUInteger generation = _generation;
    for (NSUInteger i = 0; i < length; i++) {
        if (bytes[i] != '\n' && bytes[i] != '\r') continue;
        if (bytes[i] == '\r' && i + 1 == length) break;   // maybe half of a "\r\n" still to come
        NSString *line = [[NSString alloc] initWithBytes:bytes + start length:i - start encoding:NSUTF8StringEncoding] ?: @"";
        if (bytes[i] == '\r' && i + 1 < length && bytes[i + 1] == '\n') i++;
        start = i + 1;
        [self line:line];
        if (generation != _generation) return;   // the line reconnected (resync)
    }
    [_buffer replaceBytesInRange:NSMakeRange(0, start) withBytes:NULL length:0];
}

- (void)line:(NSString *)line {
    if (line.length == 0) {
        if (_data) [self event:_event.length ? _event : @"message" data:_data];
        _event = nil;
        _data = nil;
        return;
    }
    if ([line hasPrefix:@":"]) return;   // keep-alive
    NSRange colon = [line rangeOfString:@":"];
    NSString *field = colon.location == NSNotFound ? line : [line substringToIndex:colon.location];
    NSString *value = colon.location == NSNotFound ? @"" : [line substringFromIndex:colon.location + 1];
    if ([value hasPrefix:@" "]) value = [value substringFromIndex:1];
    if ([field isEqualToString:@"event"]) _event = value;
    else if ([field isEqualToString:@"data"]) _data = _data ? [_data stringByAppendingFormat:@"\n%@", value] : value;
}

- (void)event:(NSString *)name data:(NSString *)data {
    NSDictionary *payload = MHLiveObject([NSJSONSerialization JSONObjectWithData:[data dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil]);
    if (!payload) return;
    if ([name isEqualToString:@"ready"]) {
        _attempts = 0;
        _renewed = NO;
        _reportedFailure = NO;
    } else if ([name isEqualToString:@"resync"]) {
        _needsSnapshot = YES;   // the server cannot cover the gap: the snapshot is exact
        [self connect];
    } else if ([self.positions apply:name payload:payload]) {
        [self draw];
    }
}

- (void)URLSession:(NSURLSession *)session task:(NSURLSessionTask *)task didCompleteWithError:(NSError *)error {
    if (![self current:task] || _closed || _paused) return;
    NSUInteger generation = _generation;
    _stream = nil;
    if (_errorBody) {
        [self failed:generation status:_status message:[MHLiveFeed messageIn:_errorBody status:_status] retryAfter:_retryAfterMs];
    } else if (error) {
        if (error.code == NSURLErrorCancelled) return;
        [self failed:generation status:0 message:error.localizedDescription retryAfter:-1];
    } else {
        [self retryAfter:1.0 generation:generation];   // the server ended the stream: carry on from the last event
    }
}

#pragma mark failure, retry, drawing

- (void)failed:(NSUInteger)generation status:(NSInteger)status message:(NSString *)message retryAfter:(long long)retryAfterMs {
    if (generation != _generation || _closed || _paused) return;
    if (status == 401 && !MHLiveTracking.viewingToken && MHLiveTracking.tokenProvider && !_renewed) {
        _renewed = YES;   // an expired viewing token: fetch another and try once more at once
        [self connect];
        return;
    }
    if (!_reportedFailure) {
        _reportedFailure = YES;
        NSLog(@"MapHero Live Tracking project %@: %@", self.project, message ?: @"");
        MHLiveTrackingErrorHandler handler = MHLiveTracking.errorHandler;
        if (handler) handler(self.project, status, message ?: @"");
    }
    NSTimeInterval delay;
    if (status == 401 || status == 403 || status == 404) {
        delay = 5 * 60;   // refused: the same credential gets the same answer for a while
    } else if (retryAfterMs > 0) {
        delay = retryAfterMs / 1000.0;
    } else {
        double backoff = MIN(60.0, pow(2, MIN(_attempts, (NSUInteger)6)));
        delay = backoff * (0.75 + arc4random_uniform(1000) / 2000.0);
    }
    _attempts++;
    _renewed = NO;
    [self retryAfter:delay generation:generation];
}

- (void)retryAfter:(NSTimeInterval)delay generation:(NSUInteger)generation {
    _retryPending = YES;
    __weak MHLiveFeed *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        MHLiveFeed *feed = weakSelf;
        if (!feed || generation != feed->_generation) return;
        feed->_retryPending = NO;
        [feed connect];
    });
}

- (void)draw {
    if (_drawPending) return;
    _drawPending = YES;
    NSTimeInterval wait = MAX(0, MHLiveDrawInterval - (NSDate.date.timeIntervalSince1970 - _lastDraw));
    __weak MHLiveFeed *weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(wait * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        MHLiveFeed *feed = weakSelf;
        if (!feed) return;
        feed->_drawPending = NO;
        [feed drawNow];
    });
}

- (void)drawNow {
    if (_closed) return;
    _lastDraw = NSDate.date.timeIntervalSince1970;
    [self.owner drawFeed:self];
}

- (NSData *)collectionNow {
    double now = NSDate.date.timeIntervalSince1970 * 1000.0;
    self.drawnStatuses = [self.positions statuses:now];
    return [self.positions collection:now];
}

@end

#pragma mark - the map's live sources

@implementation MHLiveSources

- (instancetype)initPrivate {
    if (self = [super init]) {
        _fromStyle = @{};
        _runtime = [NSMutableDictionary dictionary];
        _feeds = [NSMutableDictionary dictionary];
        [MHLiveAllMaps() addObject:self];
    }
    return self;
}

- (NSDictionary<NSString *, NSString *> *)sources {
    NSMutableDictionary *all = [self.fromStyle mutableCopy];
    [all addEntriesFromDictionary:self.runtime];
    return all;
}

- (void)styleDidFinishLoading:(MHStyle *)style {
    if (self.closed) return;
    self.style = style;
    [self.runtime removeAllObjects];   // sources added at runtime belonged to the previous style
    self.fromStyle = MHLiveSourcesInStyleJSON(@(style.rawStyle->getJSON().c_str()));
    for (NSString *identifier in self.fromStyle) {
        [self ensureSource:identifier];
    }
    [self sync:YES];
}

- (void)addSourceWithIdentifier:(NSString *)identifier project:(NSString *)project {
    if (self.closed || !self.style) {
        [NSException raise:NSInternalInconsistencyException format:@"Add a live source once the style has loaded."];
    }
    [self ensureSource:identifier];
    self.runtime[identifier] = project;
    [self sync:NO];
}

- (void)removeSourceWithIdentifier:(NSString *)identifier {
    [self.runtime removeObjectForKey:identifier];
    if (self.fromStyle[identifier]) {
        NSMutableDictionary *rest = [self.fromStyle mutableCopy];
        [rest removeObjectForKey:identifier];
        self.fromStyle = rest;
    }
    [self sync:NO];
}

- (void)pause {
    self.paused = YES;
    for (MHLiveFeed *feed in self.feeds.allValues) [feed pause];
}

- (void)resume {
    self.paused = NO;
    for (MHLiveFeed *feed in self.feeds.allValues) [feed resume];
}

- (void)close {
    self.closed = YES;
    for (MHLiveFeed *feed in self.feeds.allValues) [feed close];
    [self.feeds removeAllObjects];
    [self.statusTimer invalidate];
    self.statusTimer = nil;
    [MHLiveAllMaps() removeObject:self];
}

- (void)credentialsChanged {
    self.providedToken = nil;
    for (MHLiveFeed *feed in self.feeds.allValues) [feed restart];
}

- (void)ensureSource:(NSString *)identifier {
    MHStyle *style = self.style;
    if (style && ![style sourceWithIdentifier:identifier]) {
        // The renderer skipped the "live" source it does not know; its layers draw from this one instead.
        [style addSource:[[MHShapeSource alloc] initWithIdentifier:identifier shape:nil options:nil]];
    }
}

- (void)sync:(BOOL)newStyle {
    NSMutableDictionary<NSString *, NSMutableOrderedSet<NSString *> *> *byProject = [NSMutableDictionary dictionary];
    [self.sources enumerateKeysAndObjectsUsingBlock:^(NSString *identifier, NSString *project, BOOL *stop) {
        if (!byProject[project]) byProject[project] = [NSMutableOrderedSet orderedSet];
        [byProject[project] addObject:identifier];
    }];
    for (NSString *project in self.feeds.allKeys) {
        if (!byProject[project]) {
            [self.feeds[project] close];
            [self.feeds removeObjectForKey:project];
        }
    }
    [byProject enumerateKeysAndObjectsUsingBlock:^(NSString *project, NSMutableOrderedSet<NSString *> *identifiers, BOOL *stop) {
        MHLiveFeed *feed = self.feeds[project];
        BOOL fresh = !feed;
        if (fresh) {
            feed = [[MHLiveFeed alloc] initWithOwner:self project:project];
            self.feeds[project] = feed;
        }
        BOOL added = ![identifiers.set isSubsetOfSet:feed.sourceIds.set];
        [feed.sourceIds removeAllObjects];
        [feed.sourceIds unionOrderedSet:identifiers];
        if (fresh) {
            if (!self.paused) [feed start];
        } else if (newStyle || added) {
            [feed drawNow];   // the new style's sources are empty: show what is already known
        }
    }];
    [self.statusTimer invalidate];
    self.statusTimer = nil;
    if (self.feeds.count) {
        __weak MHLiveSources *weakSelf = self;
        self.statusTimer = [NSTimer scheduledTimerWithTimeInterval:MHLiveStatusTick repeats:YES block:^(NSTimer *timer) {
            [weakSelf tick];
        }];
    }
}

- (void)tick {
    double now = NSDate.date.timeIntervalSince1970 * 1000.0;
    for (MHLiveFeed *feed in self.feeds.allValues) {
        if (![[feed.positions statuses:now] isEqualToString:feed.drawnStatuses]) [feed draw];
    }
}

- (void)drawFeed:(MHLiveFeed *)feed {
    MHStyle *style = self.style;
    if (!style || self.feeds[feed.project] != feed) return;
    NSData *data = [feed collectionNow];
    std::string json((const char *)data.bytes, data.length);
    mbgl::style::conversion::Error error;
    std::optional<mbgl::GeoJSON> geojson = mbgl::style::conversion::parseGeoJSON(json, error);
    if (!geojson) return;
    for (NSString *identifier in feed.sourceIds) {
        MHShapeSource *source = (MHShapeSource *)[style sourceWithIdentifier:identifier];
        if ([source isKindOfClass:[MHShapeSource class]] && source.rawSource) {
            static_cast<mbgl::style::GeoJSONSource *>(source.rawSource)->setGeoJSON(*geojson);
        }
    }
}

- (void)headers:(BOOL)renew completion:(void (^)(NSDictionary *, NSInteger, NSString *))completion {
    NSMutableDictionary *headers = [NSMutableDictionary dictionaryWithObject:@"ios" forKey:@"X-MapHero-Client"];
    NSString *bundle = NSBundle.mainBundle.bundleIdentifier;
    if (bundle.length) headers[@"X-MapHero-Ios-Bundle"] = bundle;
    NSString *token = MHLiveTracking.viewingToken;
    MHLiveTrackingTokenProvider provider = MHLiveTracking.tokenProvider;
    if (!token && provider) {
        if (!renew && self.providedToken) {
            headers[@"Authorization"] = [@"Bearer " stringByAppendingString:self.providedToken];
            completion(headers, 0, nil);
            return;
        }
        __weak MHLiveSources *weakSelf = self;
        provider(^(NSString *provided) {
            dispatch_async(dispatch_get_main_queue(), ^{
                if (!provided.length) {
                    completion(nil, 401, @"The Live Tracking token provider returned no token.");
                    return;
                }
                weakSelf.providedToken = provided;
                headers[@"Authorization"] = [@"Bearer " stringByAppendingString:provided];
                completion(headers, 0, nil);
            });
        });
        return;
    }
    if (token) {
        headers[@"Authorization"] = [@"Bearer " stringByAppendingString:token];
        completion(headers, 0, nil);
        return;
    }
    NSString *key = MHSettings.apiKey;
    if (!key.length) {
        completion(nil, 401, @"There is no API key to read Live Tracking positions with.");
    } else if ([key hasPrefix:@"mh_lv_"]) {
        headers[@"Authorization"] = [@"Bearer " stringByAppendingString:key];
        completion(headers, 0, nil);
    } else if ([key hasPrefix:@"mh_pk_"]) {
        headers[@"X-API-Key"] = key;
        completion(headers, 0, nil);
    } else {
        completion(nil, 401, @"Live Tracking needs a publishable API key (mh_pk_) or a viewing token.");
    }
}

@end
