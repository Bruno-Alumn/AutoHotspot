// SPDX-License-Identifier: GPL-3.0-only
import Foundation

private let base = "https://github.com/Bruno-Alumn/AutoHotspot/releases"

private func asset(_ name: String, _ url: String? = nil) -> GitHubRelease.Asset {
    .init(name: name, browserDownloadUrl: url ?? "\(base)/download/v0/\(name)")
}

private func version(_ text: String) throws -> SemVer {
    try unwrap(SemVer(text), "\"\(text)\" should be a version")
}

/// GitHub's answer for the 2.0.0 release, cut down to a few of its many fields.
private let published = """
    {
      "url": "https://api.github.com/repos/Bruno-Alumn/AutoHotspot/releases/1",
      "html_url": "\(base)/tag/v2.0.0",
      "id": 1,
      "tag_name": "v2.0.0",
      "name": "AutoHotspot v2.0.0",
      "draft": false,
      "prerelease": false,
      "author": {"login": "Bruno-Alumn", "id": 1},
      "assets": [
        {"name": "AutoHotspot-v2.0.0.apk", "size": 12064975, "uploader": null,
         "browser_download_url": "\(base)/download/v2.0.0/AutoHotspot-v2.0.0.apk"},
        {"name": "AutoHotspotBar-macos-v2.0.0.zip", "size": 212998,
         "browser_download_url": "\(base)/download/v2.0.0/AutoHotspotBar-macos-v2.0.0.zip"}
      ],
      "body": "Notes"
    }
    """

func updateTests() {
    suite("Versions")

    test("reads the forms a version is written in") {
        expectEqual(try version("2.1.0"), SemVer(2, 1, 0))
        expectEqual(try version("v2.1.0"), SemVer(2, 1, 0))
        expectEqual(try version("V10.20.30"), SemVer(10, 20, 30))
        expectEqual(try version(" 2.1.0\n"), SemVer(2, 1, 0))
        expectEqual(try version("2.1"), SemVer(2, 1, 0))
        expectEqual(try version("3"), SemVer(3, 0, 0))
        expectEqual(try version("2.2.0-beta.1"), SemVer(2, 2, 0, prerelease: ["beta", "1"]))
        expectEqual(try version("2.2.0-rc-1+build.7"), SemVer(2, 2, 0, prerelease: ["rc-1"]))
        expectEqual(try version("2.1.0+20261222"), SemVer(2, 1, 0))
    }

    test("turns down what isn't a version") {
        for text in ["", "v", "latest", "2.", ".1", "2..1", "2.1.0.4", "2.x.0", "-1.0.0", "2.1.0-",
                     "2.1.0-beta..1", "2.1.0+", "2.1.0 beta", "٢.١.٠", "1.99999999999999999999.0",
                     "vv2.1.0", "2,1,0", "1.0.0-01", "1.0.0-beta.01"] {
            expectNil(SemVer(text), "\"\(text)\"")
        }
        expectEqual(SemVer("1.0.0-0"), SemVer(1, 0, 0, prerelease: ["0"]))
        expectEqual(SemVer("1.0.0-0a"), SemVer(1, 0, 0, prerelease: ["0a"]))
    }

    test("writes itself the way it was read") {
        expectEqual("\(try version("v2.1"))", "2.1.0")
        expectEqual("\(try version("2.2.0-beta.1+build"))", "2.2.0-beta.1")
    }

    test("compares numbers as numbers, not as text") {
        expect(try version("2.1.0") > version("2.0.0"))
        expect(try version("2.0.1") > version("2.0.0"))
        expect(try version("3.0.0") > version("2.99.99"))
        expect(try version("2.10.0") > version("2.9.0"))
        expect(try version("2.0.10") > version("2.0.9"))
        expect(try version("10.0.0") > version("9.9.9"))
        expect(try version("2.1") == version("v2.1.0"))
        expect(try !(version("2.1.0") > version("2.1.0")))
        expect(try !(version("2.1.0") < version("2.1.0")))
    }

    test("puts a pre-release before its release, in the order of semver.org") {
        let order = ["1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta",
                     "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0", "1.0.1-rc.1", "1.0.1"]
        for (lower, higher) in zip(order, order.dropFirst()) {
            expect(try version(lower) < version(higher), "\(lower) < \(higher)")
            expect(try !(version(higher) < version(lower)), "not \(higher) < \(lower)")
        }
        expectEqual(try order.shuffled().map(version).sorted().map { "\($0)" }, order)
    }

    test("ignores build metadata when comparing") {
        expect(try version("2.1.0+a") == version("2.1.0+b"))
        expect(try version("2.1.1+a") > version("2.1.0+z"))
    }

    suite("Update check")

    test("picks the Mac zip out of a release's files") {
        let picked = try unwrap(UpdateCheck.pickAsset([
            asset("AutoHotspot-v2.1.0.apk"),
            asset("AutoHotspot-v2.1.0.apk.idsig"),
            asset("AutoHotspotBar-macos-v2.1.0.zip"),
            asset("Source code (zip)"),
        ]))
        expectEqual(picked.version, SemVer(2, 1, 0))
        expectEqual(picked.url.absoluteString, "\(base)/download/v0/AutoHotspotBar-macos-v2.1.0.zip")
    }

    test("takes the newest of several Mac zips") {
        let picked = try unwrap(UpdateCheck.pickAsset([
            asset("AutoHotspotBar-macos-v2.9.0.zip"),
            asset("AutoHotspotBar-macos-v2.10.0.zip"),
            asset("AutoHotspotBar-macos-v2.10.0-beta.1.zip"),
        ]))
        expectEqual(picked.version, SemVer(2, 10, 0))
    }

    test("leaves out files that only look like the Mac zip") {
        expectNil(UpdateCheck.pickAsset([]).map(\.version))
        for name in ["AutoHotspot-v2.1.0.apk", "AutoHotspotBar-macos-v2.1.0.zip.sha256",
                     "AutoHotspotBar-macos-v2.1.0.dmg", "AutoHotspotBar-macos-v.zip",
                     "AutoHotspotBar-macos-vv2.1.0.zip", "AutoHotspotBar-macos-v 2.1.0 .zip",
                     "AutoHotspotBar-macos-vlatest.zip", "AutoHotspotBar-macos-v2.1.0 (1).zip",
                     "Old-AutoHotspotBar-macos-v2.1.0.zip", "AutoHotspotBar-linux-v2.1.0.zip"] {
            expectNil(UpdateCheck.assetVersion(name), name)
            expectNil(UpdateCheck.pickAsset([asset(name)]).map(\.version), name)
        }
        expectEqual(UpdateCheck.assetVersion("autohotspotbar-macos-V2.1.0.ZIP"), SemVer(2, 1, 0))
        expectNil(UpdateCheck.pickAsset([.init(name: nil, browserDownloadUrl: nil)]).map(\.version))
        expectNil(UpdateCheck.pickAsset(
            [.init(name: "AutoHotspotBar-macos-v2.1.0.zip", browserDownloadUrl: nil)]).map(\.version))
    }

    test("only opens links into this project on GitHub") {
        expectEqual(UpdateCheck.trustedURL("\(base)/tag/v2.1.0")?.absoluteString, "\(base)/tag/v2.1.0")
        expectEqual(UpdateCheck.trustedURL(base)?.absoluteString, base)
        expectEqual(UpdateCheck.trustedURL("HTTPS://GitHub.com/bruno-alumn/autohotspot/releases/latest")?
            .host?.lowercased(), "github.com")
        for link in [nil, "", "not a link", "http://github.com/Bruno-Alumn/AutoHotspot/releases/x.zip",
                     "https://github.com.evil.example/Bruno-Alumn/AutoHotspot/releases/x.zip",
                     "https://evil.example/Bruno-Alumn/AutoHotspot/releases/x.zip",
                     "https://github.com/Someone-Else/AutoHotspot/releases/x.zip",
                     "https://github.com/Bruno-Alumn/AutoHotspot-Fork/releases/x.zip",
                     "https://github.com/Bruno-Alumn/AutoHotspot/releases-evil/x.zip",
                     "https://github.com/Bruno-Alumn/AutoHotspot/releases/../../../evil/repo",
                     "https://github.com/Bruno-Alumn/AutoHotspot/releases/%2e%2e/%2e%2e/evil",
                     "https://github.com@evil.example/Bruno-Alumn/AutoHotspot/releases/x.zip",
                     "https://user:pw@github.com/Bruno-Alumn/AutoHotspot/releases/x.zip",
                     "https://github.com:8443/Bruno-Alumn/AutoHotspot/releases/x.zip",
                     "file:///Bruno-Alumn/AutoHotspot/releases/x.zip",
                     "javascript:alert(1)"] as [String?] {
            expectNil(UpdateCheck.trustedURL(link), link ?? "nil")
        }
        // A zip hosted elsewhere is passed over, and the update points at the release's page.
        let release = GitHubRelease(tagName: "v2.1.0", htmlUrl: "\(base)/tag/v2.1.0", assets: [
            asset("AutoHotspotBar-macos-v2.1.0.zip", "https://evil.example/AutoHotspotBar-macos-v2.1.0.zip"),
        ])
        guard case .available(let update) = try UpdateCheck.evaluate(release, current: SemVer(2, 0, 0)) else {
            return expect(false, "expected an update")
        }
        expect(!update.isDirectDownload)
        expectEqual(update.downloadURL.absoluteString, "\(base)/tag/v2.1.0")
    }

    test("offers a newer release with a link straight to the zip") {
        let release = try unwrap(GitHubRelease(json: Data(published.utf8)))
        expectEqual(release.tagName, "v2.0.0")
        expectEqual(release.assets?.count, 2)
        guard case .available(let update) = try UpdateCheck.evaluate(release, current: SemVer(1, 9, 0)) else {
            return expect(false, "expected an update")
        }
        expectEqual(update.version, SemVer(2, 0, 0))
        expect(update.isDirectDownload)
        expectEqual(update.downloadURL.absoluteString,
                    "\(base)/download/v2.0.0/AutoHotspotBar-macos-v2.0.0.zip")
        expectEqual(update.pageURL.absoluteString, "\(base)/tag/v2.0.0")
        expectEqual(update.menuTitle, "Download Update (v2.0.0)…")
    }

    test("says up to date for the same or an older release") {
        let release = try unwrap(GitHubRelease(json: Data(published.utf8)))
        expectEqual(try UpdateCheck.evaluate(release, current: SemVer(2, 0, 0)),
                    .upToDate(latest: SemVer(2, 0, 0)))
        expectEqual(try UpdateCheck.evaluate(release, current: SemVer(2, 1, 0)),
                    .upToDate(latest: SemVer(2, 0, 0)))
        // A build that is ahead of its own release, as a beta is, gets the release.
        expect(try UpdateCheck.evaluate(release, current: version("2.0.0-beta.2"))
            != .upToDate(latest: SemVer(2, 0, 0)))
    }

    test("falls back to the release's page when it has no Mac zip") {
        let release = GitHubRelease(tagName: "v2.2.0", htmlUrl: "\(base)/tag/v2.2.0",
                                    assets: [asset("AutoHotspot-v2.2.0.apk")])
        guard case .available(let update) = try UpdateCheck.evaluate(release, current: SemVer(2, 1, 0)) else {
            return expect(false, "expected an update")
        }
        expectEqual(update.version, SemVer(2, 2, 0))
        expect(!update.isDirectDownload)
        expectEqual(update.downloadURL.absoluteString, "\(base)/tag/v2.2.0")
        // And to the list of releases when the release names no page either.
        let bare = GitHubRelease(tagName: "2.2.0")
        guard case .available(let other) = try UpdateCheck.evaluate(bare, current: SemVer(2, 1, 0)) else {
            return expect(false, "expected an update")
        }
        expectEqual(other.downloadURL, UpdateCheck.releasesPage)
        expectEqual(other.pageURL, UpdateCheck.releasesPage)
    }

    test("goes by the zip's version when a release only changed the Android app") {
        let release = GitHubRelease(tagName: "v2.2.0", htmlUrl: "\(base)/tag/v2.2.0", assets: [
            asset("AutoHotspot-v2.2.0.apk"), asset("AutoHotspotBar-macos-v2.1.0.zip"),
        ])
        expectEqual(try UpdateCheck.evaluate(release, current: SemVer(2, 1, 0)),
                    .upToDate(latest: SemVer(2, 1, 0)))
    }

    test("makes sense of GitHub's other answers") {
        let current = SemVer(2, 1, 0)
        func outcome(_ status: Int, _ body: String) -> Result<UpdateOutcome, UpdateError> {
            UpdateCheck.outcome(status: status, body: Data(body.utf8), current: current)
        }
        expectEqual(outcome(200, published), .success(.upToDate(latest: SemVer(2, 0, 0))))
        expectEqual(outcome(404, "{\"message\":\"Not Found\"}"), .failure(.noReleases))
        expectEqual(outcome(403, "{\"message\":\"API rate limit exceeded\"}"), .failure(.rateLimited))
        expectEqual(outcome(429, ""), .failure(.rateLimited))
        expectEqual(outcome(500, "oops"), .failure(.http(500)))
        expectEqual(outcome(200, "<html>captive portal</html>"), .failure(.badReply))
        expectEqual(outcome(200, "[]"), .failure(.badReply))
        expectEqual(outcome(200, "{}"), .failure(.badReply))
        expectEqual(outcome(200, "{\"tag_name\":\"nightly\"}"), .failure(.badReply))
        expectEqual(outcome(200, "{\"tag_name\":\"v9.0.0\",\"prerelease\":true}"), .failure(.noReleases))
        expectEqual(outcome(200, "{\"tag_name\":\"v9.0.0\",\"draft\":true}"), .failure(.noReleases))
        // Fields of the wrong kind don't take the app down; the answer just isn't used.
        expectEqual(outcome(200, "{\"tag_name\":2,\"assets\":\"none\"}"), .failure(.badReply))
        for error in [UpdateError.offline("The Internet connection appears to be offline."),
                      .rateLimited, .noReleases, .http(500), .badReply] {
            expect(!error.message.isEmpty)
        }
    }

    test("looks again once a day has gone by") {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        expect(UpdateCheck.isDue(lastCheck: nil, now: now))
        expect(!UpdateCheck.isDue(lastCheck: now, now: now))
        expect(!UpdateCheck.isDue(lastCheck: now.addingTimeInterval(-23 * 3600), now: now))
        expect(UpdateCheck.isDue(lastCheck: now.addingTimeInterval(-24 * 3600), now: now))
        expect(UpdateCheck.isDue(lastCheck: now.addingTimeInterval(-30 * 24 * 3600), now: now))
        // The clock was set back since the last look.
        expect(UpdateCheck.isDue(lastCheck: now.addingTimeInterval(3600), now: now))
    }

    test("restores a saved update across launches and clears it once caught up") {
        withFreshDefaults { defaults in
            defaults.set("2.3.0", forKey: "updateFoundVersion")
            defaults.set("\(base)/download/v2.3.0/AutoHotspotBar-macos-v2.3.0.zip",
                         forKey: "updateFoundDownload")
            defaults.set("\(base)/tag/v2.3.0", forKey: "updateFoundPage")

            let older = UpdateChecker(current: SemVer(2, 1, 1), defaults: defaults)
            expectEqual(older.available?.version, SemVer(2, 3, 0))
            expect(older.available?.isDirectDownload == true)
            expect(!older.checksAutomatically)

            let caughtUp = UpdateChecker(current: SemVer(2, 3, 0), defaults: defaults)
            expectNil(caughtUp.available)

            // Untrusted persisted download URL is ignored and falls back to the trusted page URL.
            defaults.set("https://evil.example/AutoHotspotBar-macos-v2.3.0.zip",
                         forKey: "updateFoundDownload")
            let guarded = UpdateChecker(current: SemVer(2, 1, 1), defaults: defaults)
            expect(guarded.available?.isDirectDownload == false)
            expectEqual(guarded.available?.downloadURL.absoluteString, "\(base)/tag/v2.3.0")
        }
    }

    test("isTrustedAPIURL and outcome enforce HTTPS GitHub hosts and 1 MB response cap") {
        for ok in ["https://api.github.com/repos/Bruno-Alumn/AutoHotspot/releases/latest",
                   "https://github.com/Bruno-Alumn/AutoHotspot/releases/latest",
                   "https://api.github.com:443/repos/Bruno-Alumn/AutoHotspot/releases/latest"] {
            expect(UpdateCheck.isTrustedAPIURL(URL(string: ok)), ok)
        }
        for bad in ["http://api.github.com/repos/x", "https://evil.example/repos/x",
                    "https://api.github.com.evil.example/repos/x",
                    "https://user:pass@api.github.com/repos/x",
                    "https://api.github.com:8443/repos/x"] {
            expect(!UpdateCheck.isTrustedAPIURL(URL(string: bad)), bad)
        }
        let oversized = Data(repeating: UInt8(ascii: " "), count: UpdateCheck.maxResponseBytes + 1)
        expectEqual(UpdateCheck.outcome(status: 200, body: oversized, current: SemVer(2, 0, 0)),
                    .failure(.badReply))
    }
}
