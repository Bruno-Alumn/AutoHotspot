// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// A version as in "2.1.0", "v2.1" or "2.2.0-beta.1", ordered as semver.org says.
struct SemVer: Comparable, CustomStringConvertible {
    let major: Int
    let minor: Int
    let patch: Int
    /// The parts after a hyphen, "beta" and "1" in "2.2.0-beta.1". Empty for a release.
    let prerelease: [String]

    init(_ major: Int, _ minor: Int, _ patch: Int, prerelease: [String] = []) {
        self.major = major
        self.minor = minor
        self.patch = patch
        self.prerelease = prerelease
    }

    /// Nil for anything that isn't one to three numbers with dots between them, with an
    /// optional "v" in front and an optional pre-release or build after. "2.1" is 2.1.0.
    init?(_ text: String) {
        var rest = Substring(text.trimmingCharacters(in: .whitespacesAndNewlines))
        if rest.first == "v" || rest.first == "V" { rest = rest.dropFirst() }
        // Build metadata, after a plus, says nothing about which version is newer.
        if let plus = rest.firstIndex(of: "+") {
            guard Self.areIdentifiers(rest[rest.index(after: plus)...]) else { return nil }
            rest = rest[..<plus]
        }
        var prerelease: [String] = []
        if let hyphen = rest.firstIndex(of: "-") {
            let tail = rest[rest.index(after: hyphen)...]
            guard Self.arePrereleaseIdentifiers(tail) else { return nil }
            prerelease = tail.split(separator: ".").map(String.init)
            rest = rest[..<hyphen]
        }
        let numbers = rest.split(separator: ".", omittingEmptySubsequences: false).map(Self.number)
        guard (1...3).contains(numbers.count), !numbers.contains(nil) else { return nil }
        self.init(numbers[0] ?? 0, numbers.count > 1 ? numbers[1] ?? 0 : 0,
                  numbers.count > 2 ? numbers[2] ?? 0 : 0, prerelease: prerelease)
    }

    var description: String {
        "\(major).\(minor).\(patch)"
            + (prerelease.isEmpty ? "" : "-" + prerelease.joined(separator: "."))
    }

    static func < (a: SemVer, b: SemVer) -> Bool {
        if a.major != b.major { return a.major < b.major }
        if a.minor != b.minor { return a.minor < b.minor }
        if a.patch != b.patch { return a.patch < b.patch }
        // A pre-release comes before its release: 2.2.0-beta < 2.2.0.
        if a.prerelease.isEmpty || b.prerelease.isEmpty {
            return !a.prerelease.isEmpty && b.prerelease.isEmpty
        }
        for (x, y) in zip(a.prerelease, b.prerelease) where x != y {
            switch (number(Substring(x)), number(Substring(y))) {
            case let (p?, q?): return p < q
            // Numbers come before words.
            case (_?, nil): return true
            case (nil, _?): return false
            case (nil, nil): return x < y
            }
        }
        return a.prerelease.count < b.prerelease.count
    }

    /// Digits only, and few enough of them to fit an Int on any Mac.
    private static func number(_ text: Substring) -> Int? {
        guard !text.isEmpty, text.count <= 9, text.allSatisfy({ $0.isASCII && $0.isNumber }) else {
            return nil
        }
        return Int(text)
    }

    /// Dot-separated runs of ASCII letters, digits and hyphens, none of them empty.
    private static func areIdentifiers(_ text: Substring) -> Bool {
        let parts = text.split(separator: ".", omittingEmptySubsequences: false)
        return !parts.isEmpty && parts.allSatisfy { part in
            !part.isEmpty && part.allSatisfy {
                $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-")
            }
        }
    }

    /// SemVer 2.0.0 §9: numeric pre-release identifiers must not include leading zeroes.
    private static func arePrereleaseIdentifiers(_ text: Substring) -> Bool {
        guard areIdentifiers(text) else { return false }
        return text.split(separator: ".", omittingEmptySubsequences: false).allSatisfy { part in
            let allDigits = part.allSatisfy { $0.isASCII && $0.isNumber }
            return !allDigits || part.count == 1 || part.first != "0"
        }
    }
}

/// The parts of GitHub's answer to "releases/latest" that the app reads.
struct GitHubRelease: Decodable, Equatable {
    struct Asset: Decodable, Equatable {
        var name: String?
        var browserDownloadUrl: String?
    }

    var tagName: String?
    var htmlUrl: String?
    var draft: Bool?
    var prerelease: Bool?
    var assets: [Asset]?

    init(tagName: String?, htmlUrl: String? = nil, draft: Bool? = nil, prerelease: Bool? = nil,
         assets: [Asset]? = nil) {
        self.tagName = tagName
        self.htmlUrl = htmlUrl
        self.draft = draft
        self.prerelease = prerelease
        self.assets = assets
    }

    init?(json: Data) {
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        guard let release = try? decoder.decode(GitHubRelease.self, from: json) else { return nil }
        self = release
    }
}

/// A newer AutoHotspot for Mac than the one that is running.
struct AppUpdate: Equatable {
    let version: SemVer
    /// The Mac app's zip when the release has one, or else the release's page.
    let downloadURL: URL
    /// The release's page, with its notes.
    let pageURL: URL
    /// Whether `downloadURL` is the zip itself.
    let isDirectDownload: Bool

    /// The line in the menu.
    var menuTitle: String { "Download Update (v\(version))…" }
}

enum UpdateOutcome: Equatable {
    /// Nothing newer is out. `latest` is the newest version there is for the Mac.
    case upToDate(latest: SemVer)
    case available(AppUpdate)
}

enum UpdateError: Error, Equatable {
    /// GitHub couldn't be reached; the text is the system's own description of why.
    case offline(String)
    case rateLimited
    case noReleases
    case http(Int)
    case badReply

    var message: String {
        switch self {
        case .offline(let reason): return reason
        case .rateLimited:
            return "GitHub is taking no more requests from this network for now. "
                + "Try again in an hour."
        case .noReleases: return "No release has been published yet."
        case .http(let code): return "GitHub answered with an error (\(code)). Try again later."
        case .badReply: return "GitHub's answer couldn't be read. Try again later."
        }
    }
}

/// Reads GitHub's answer and decides whether it is news. Everything here is plain arithmetic on
/// what came back, so it can be tested without a network.
enum UpdateCheck {
    static let repository = "Bruno-Alumn/AutoHotspot"
    static let latestReleaseAPI = URL(
        string: "https://api.github.com/repos/\(repository)/releases/latest")!
    /// Where to send someone when a release names no page of its own.
    static let releasesPage = URL(string: "https://github.com/\(repository)/releases/latest")!
    /// The Mac app is published as "AutoHotspotBar-macos-v2.1.0.zip", next to the Android APK.
    static let assetPrefix = "AutoHotspotBar-macos-v"
    static let assetSuffix = ".zip"
    /// How often the app looks by itself, when it has been told to.
    static let passiveInterval: TimeInterval = 24 * 60 * 60
    /// Caps JSON metadata responses (matching Android AppUpdater.MAX_JSON_BYTES).
    static let maxResponseBytes = 1024 * 1024
    static let maxRedirectHops = 5

    /// True only for HTTPS GitHub API/web hosts (no userinfo, default port 443).
    static func isTrustedAPIURL(_ url: URL?) -> Bool {
        guard let url, let parts = URLComponents(url: url, resolvingAgainstBaseURL: true),
              parts.scheme?.lowercased() == "https",
              parts.user == nil, parts.password == nil,
              parts.port == nil || parts.port == 443,
              let host = parts.host?.lowercased() else { return false }
        return host == "api.github.com" || host == "github.com" || host.hasSuffix(".github.com")
    }

    /// The version in a Mac asset's name, or nil for any other file of the release.
    static func assetVersion(_ name: String) -> SemVer? {
        let lower = name.lowercased()
        let (prefix, suffix) = (assetPrefix.lowercased(), assetSuffix.lowercased())
        guard lower.hasPrefix(prefix), lower.hasSuffix(suffix),
              lower.count > prefix.count + suffix.count else { return nil }
        let raw = name.dropFirst(prefix.count).dropLast(suffix.count)
        guard let first = raw.first, first.isASCII, first.isNumber,
              raw == raw.trimmingCharacters(in: .whitespacesAndNewlines) else { return nil }
        return SemVer(String(raw))
    }

    /// The release's Mac download: of several, the one with the newest version in its name.
    /// Nil when there is none, or when its link doesn't point into this project on GitHub.
    static func pickAsset(_ assets: [GitHubRelease.Asset]) -> (version: SemVer, url: URL)? {
        var best: (version: SemVer, url: URL)?
        for asset in assets {
            guard let name = asset.name, let version = assetVersion(name),
                  let url = trustedURL(asset.browserDownloadUrl) else { continue }
            if best == nil || version > best!.version { best = (version, url) }
        }
        return best
    }

    /// The link, if it is an https page or download of this project on github.com. The answer
    /// is opened in the browser, so nothing else gets through.
    static func trustedURL(_ text: String?) -> URL? {
        guard let text, let parts = URLComponents(string: text),
              parts.scheme?.lowercased() == "https",
              parts.host?.lowercased() == "github.com",
              parts.user == nil, parts.password == nil, parts.port == nil else { return nil }
        let path = parts.path
        let segments = path.split(separator: "/")
        guard !segments.contains("..") else { return nil }
        let lowerPath = path.lowercased()
        let allowed = "/\(repository.lowercased())/releases"
        guard lowerPath == allowed || lowerPath.hasPrefix(allowed + "/"),
              let url = parts.url else { return nil }
        return url
    }

    /// Compares a release with the running version.
    ///
    /// A release holds the Android app and the Mac app under one tag. When it has a Mac zip, the
    /// version in the zip's name is the Mac's, so a release that only changed the Android app
    /// and kept the old zip isn't offered as news. Without a zip the tag counts, and the
    /// download is the release's page.
    static func evaluate(_ release: GitHubRelease, current: SemVer) throws -> UpdateOutcome {
        guard release.draft != true, release.prerelease != true else {
            throw UpdateError.noReleases
        }
        let page = trustedURL(release.htmlUrl) ?? releasesPage
        let asset = pickAsset(release.assets ?? [])
        guard let latest = asset?.version ?? release.tagName.flatMap(SemVer.init) else {
            throw UpdateError.badReply
        }
        guard latest > current else { return .upToDate(latest: latest) }
        return .available(AppUpdate(version: latest, downloadURL: asset?.url ?? page,
                                    pageURL: page, isDirectDownload: asset != nil))
    }

    /// What an HTTP answer from the releases API means.
    static func outcome(status: Int, body: Data,
                        current: SemVer) -> Result<UpdateOutcome, UpdateError> {
        switch status {
        case 200:
            guard body.count <= maxResponseBytes,
                  let release = GitHubRelease(json: body) else { return .failure(.badReply) }
            do {
                return .success(try evaluate(release, current: current))
            } catch {
                return .failure(error as? UpdateError ?? .badReply)
            }
        case 404: return .failure(.noReleases)
        case 403, 429: return .failure(.rateLimited)
        default: return .failure(.http(status))
        }
    }

    /// Whether a day has gone by since the last look. A last look in the future means the clock
    /// was set back, so it doesn't count.
    static func isDue(lastCheck: Date?, now: Date) -> Bool {
        guard let lastCheck else { return true }
        let since = now.timeIntervalSince(lastCheck)
        return since >= passiveInterval || since < 0
    }
}

/// Enforces HTTPS GitHub-only redirects and response size limits on update API tasks.
private final class UpdateSessionDelegate: NSObject, URLSessionDataDelegate {
    private struct TaskState {
        let current: SemVer
        let completion: (Result<UpdateOutcome, UpdateError>) -> Void
        var hops = 0
        var status: Int?
        var body = Data()
        var exceeded = false
        var rejectedRedirect = false
    }

    private var states: [Int: TaskState] = [:]

    func register(taskId: Int, current: SemVer,
                  completion: @escaping (Result<UpdateOutcome, UpdateError>) -> Void) {
        states[taskId] = TaskState(current: current, completion: completion)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        let id = task.taskIdentifier
        guard var state = states[id] else {
            completionHandler(nil)
            return
        }
        state.hops += 1
        guard state.hops <= UpdateCheck.maxRedirectHops,
              UpdateCheck.isTrustedAPIURL(request.url) else {
            state.rejectedRedirect = true
            states[id] = state
            completionHandler(nil)
            return
        }
        states[id] = state
        completionHandler(request)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask,
                    didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        let id = dataTask.taskIdentifier
        guard var state = states[id] else {
            completionHandler(.cancel)
            return
        }
        if let http = response as? HTTPURLResponse {
            state.status = http.statusCode
        }
        if response.expectedContentLength > Int64(UpdateCheck.maxResponseBytes) {
            state.exceeded = true
            states[id] = state
            completionHandler(.cancel)
            return
        }
        states[id] = state
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        let id = dataTask.taskIdentifier
        guard var state = states[id] else { return }
        if state.body.count + data.count > UpdateCheck.maxResponseBytes {
            state.exceeded = true
            state.body.removeAll()
            states[id] = state
            dataTask.cancel()
            return
        }
        state.body.append(data)
        states[id] = state
    }

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    didCompleteWithError error: Error?) {
        guard let state = states.removeValue(forKey: task.taskIdentifier) else { return }
        let result: Result<UpdateOutcome, UpdateError>
        if state.exceeded || state.rejectedRedirect {
            result = .failure(.badReply)
        } else if let error {
            let ns = error as NSError
            if ns.domain == NSURLErrorDomain && ns.code == NSURLErrorCancelled { return }
            result = .failure(.offline(error.localizedDescription))
        } else if let status = state.status {
            result = UpdateCheck.outcome(status: status, body: state.body, current: state.current)
        } else {
            result = .failure(.badReply)
        }
        DispatchQueue.main.async { state.completion(result) }
    }
}

/// Asks GitHub for the latest release: when the user chooses Check for Updates, and once a day
/// by itself if they turned that on. It is the only thing in the app that talks to anything but
/// the user's own phones, and all it sends is the request itself.
final class UpdateChecker {
    private static let automaticKey = "checksForUpdatesAutomatically"
    private static let lastCheckKey = "lastUpdateCheck"
    private static let foundVersionKey = "updateFoundVersion"
    private static let foundDownloadKey = "updateFoundDownload"
    private static let foundPageKey = "updateFoundPage"
    /// The app has been up for this long before it first looks by itself, so that a launch at
    /// login doesn't ask before the network is there.
    private static let launchDelay: TimeInterval = 30

    /// The running app's version, or nil when it has none, as when run outside its bundle.
    let current: SemVer?
    /// Called on the main queue when `available` or `isChecking` changes.
    var onChange: (() -> Void)?
    private(set) var available: AppUpdate?
    private(set) var isChecking = false
    private let defaults: UserDefaults
    private let delegate = UpdateSessionDelegate()
    private let delegateQueue: OperationQueue
    private let session: URLSession
    private var activeTask: URLSessionDataTask?
    private var pendingCompletions: [(Result<UpdateOutcome, UpdateError>) -> Void] = []
    private var timer: Timer?

    init(current: SemVer? = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String)
            .flatMap(SemVer.init),
         defaults: UserDefaults = .standard) {
        self.current = current
        self.defaults = defaults
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        self.delegateQueue = queue
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 15
        configuration.timeoutIntervalForResource = 30
        configuration.httpCookieStorage = nil
        configuration.urlCache = nil
        session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: queue)
        available = savedUpdate()
    }

    deinit {
        timer?.invalidate()
        activeTask?.cancel()
        session.invalidateAndCancel()
    }

    /// Cancels an in-flight update check without running pending callbacks (e.g. before sleep).
    func cancel() {
        activeTask?.cancel()
        activeTask = nil
        pendingCompletions.removeAll()
        if isChecking {
            isChecking = false
            onChange?()
        }
    }

    /// Off until the user turns it on: by default the app contacts nothing but their phones.
    var checksAutomatically: Bool {
        get { defaults.bool(forKey: Self.automaticKey) }
        set {
            defaults.set(newValue, forKey: Self.automaticKey)
            schedule()
            if newValue { checkIfDue() }
        }
    }

    /// Starts the daily look, if the user asked for one.
    func start() {
        schedule()
        guard checksAutomatically else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.launchDelay) { [weak self] in
            self?.checkIfDue()
        }
    }

    /// Looks if the user asked for the daily look and a day has gone by. Safe to call often.
    func checkIfDue() {
        guard checksAutomatically, !isChecking,
              UpdateCheck.isDue(lastCheck: defaults.object(forKey: Self.lastCheckKey) as? Date,
                                now: Date()) else { return }
        check { _ in }
    }

    /// Asks GitHub now. `completion` is always called asynchronously on the main queue; concurrent
    /// callers coalesce onto the active request instead of being dropped.
    func check(completion: @escaping (Result<UpdateOutcome, UpdateError>) -> Void) {
        guard let current else {
            DispatchQueue.main.async { completion(.failure(.badReply)) }
            return
        }
        pendingCompletions.append(completion)
        guard !isChecking else { return }
        isChecking = true
        onChange?()
        var request = URLRequest(url: UpdateCheck.latestReleaseAPI)
        request.cachePolicy = .reloadIgnoringLocalCacheData
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("2022-11-28", forHTTPHeaderField: "X-GitHub-Api-Version")
        // GitHub turns away requests that don't say what is asking.
        request.setValue("AutoHotspotBar/\(current)", forHTTPHeaderField: "User-Agent")
        let task = session.dataTask(with: request)
        activeTask = task
        delegateQueue.addOperation { [weak self, weak task] in
            guard let self, let task else { return }
            self.delegate.register(taskId: task.taskIdentifier, current: current) { [weak self] result in
                guard let self, self.activeTask === task else { return }
                self.activeTask = nil
                let callbacks = self.pendingCompletions
                self.pendingCompletions.removeAll()
                self.finished(result)
                callbacks.forEach { $0(result) }
            }
            task.resume()
        }
    }

    private func finished(_ result: Result<UpdateOutcome, UpdateError>) {
        isChecking = false
        if case .success(let outcome) = result {
            // A failed look doesn't count, so the next hourly tick tries again.
            defaults.set(Date(), forKey: Self.lastCheckKey)
            if case .available(let update) = outcome { available = update } else { available = nil }
            save(available)
        }
        onChange?()
    }

    /// One timer that asks every hour whether a day has gone by. A single day-long timer would
    /// come late by however long the Mac slept.
    private func schedule() {
        timer?.invalidate()
        timer = nil
        guard checksAutomatically else { return }
        let tick = Timer(timeInterval: 60 * 60, repeats: true) { [weak self] _ in
            self?.checkIfDue()
        }
        tick.tolerance = 10 * 60
        RunLoop.main.add(tick, forMode: .common)
        timer = tick
    }

    // MARK: The update found last time

    /// Kept between launches, so the menu still offers it after a restart without asking again.
    private func save(_ update: AppUpdate?) {
        defaults.set(update.map { "\($0.version)" }, forKey: Self.foundVersionKey)
        defaults.set(update?.isDirectDownload == true ? update?.downloadURL.absoluteString : nil,
                     forKey: Self.foundDownloadKey)
        defaults.set(update?.pageURL.absoluteString, forKey: Self.foundPageKey)
    }

    /// Nil once the app itself has caught up, and for links that aren't this project's.
    private func savedUpdate() -> AppUpdate? {
        guard let current,
              let version = defaults.string(forKey: Self.foundVersionKey).flatMap(SemVer.init),
              version > current else { return nil }
        let page = UpdateCheck.trustedURL(defaults.string(forKey: Self.foundPageKey))
            ?? UpdateCheck.releasesPage
        let download = UpdateCheck.trustedURL(defaults.string(forKey: Self.foundDownloadKey))
        return AppUpdate(version: version, downloadURL: download ?? page, pageURL: page,
                         isDirectDownload: download != nil)
    }
}
