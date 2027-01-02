// SPDX-License-Identifier: GPL-3.0-only
import Foundation

// Addresses, the WIFI_SYNC exchange and what PhoneStore keeps, following the Android app's
// WifiPeerStoreTest.java.

private let now: Int64 = 1_790_000_000_000
/// The phone as macOS writes its address, and the two as Android writes them.
private let phoneAddress = "aa-bb-cc-dd-ee-02"
private let phoneMac = "AA:BB:CC:DD:EE:02"
private let macMac = "AA:BB:CC:DD:EE:01"

final class MemorySecrets: SecretStore {
    var keys: [String: String] = [:]
    var unavailable = false
    var failSaves = false
    var loads = 0
    var saves = 0
    func loadKeys() -> SecretLoadResult {
        loads += 1
        return unavailable ? .unavailable : .loaded(keys)
    }
    func saveKeys(_ keys: [String: String]) -> Bool {
        saves += 1
        if failSaves { return false }
        self.keys = keys
        return true
    }
}

/// Pure in-memory UserDefaults subclass so tests never touch cfprefsd or write plist files
/// into ~/Library/Preferences/.
final class MemoryDefaults: UserDefaults {
    private var storage: [String: Any] = [:]

    init() {
        super.init(suiteName: nil)!
    }

    override func object(forKey defaultName: String) -> Any? {
        storage[defaultName]
    }

    override func set(_ value: Any?, forKey defaultName: String) {
        storage[defaultName] = value
    }

    override func set(_ value: Bool, forKey defaultName: String) {
        storage[defaultName] = value
    }

    override func removeObject(forKey defaultName: String) {
        storage.removeValue(forKey: defaultName)
    }

    override func bool(forKey defaultName: String) -> Bool {
        storage[defaultName] as? Bool ?? false
    }

    override func string(forKey defaultName: String) -> String? {
        storage[defaultName] as? String
    }

    override func stringArray(forKey defaultName: String) -> [String]? {
        storage[defaultName] as? [String]
    }

    override func dictionary(forKey defaultName: String) -> [String: Any]? {
        storage[defaultName] as? [String: Any]
    }

    override func dictionaryRepresentation() -> [String: Any] {
        storage
    }

    override func synchronize() -> Bool {
        true
    }
}

/// Runs a test with an isolated in-memory UserDefaults instance.
func withFreshDefaults(_ body: (UserDefaults) throws -> Void) rethrows {
    try body(MemoryDefaults())
}

/// What a phone answers to WIFI_SYNC: WifiPeerStore.answerSync, for a phone that reaches the
/// Mac at `macMac` and already holds `phoneKey` for it, if any.
private func phoneAnswer(to line: String, phoneKey: String = "", tailscaleIp: String = "100.101.1.2",
                         lanIp: String = "192.168.1.30") -> (reply: String, key: String)? {
    guard let message = WifiSync.parse(line) else { return nil }
    let agreed = WifiSync.agreeOnKey(mine: phoneKey, theirs: message.key)
    return (WifiSync.format(.init(key: agreed, mac: message.peerMac, peerMac: macMac,
                                  name: "S24 \"Ñ\"", tailscaleIp: tailscaleIp, lanIp: lanIp)),
            agreed)
}

/// A Mac whose clocks a test moves.
final class FakeMac {
    var wall: Int64 = 1_780_000_000_000
    private var elapsed: Int64 = 5_000_000
    private var boot = 1

    var clock: TimerClock {
        TimerClock(wallMs: { self.wall }, elapsedMs: { self.elapsed }, bootId: { "boot-\(self.boot)" })
    }

    func pass(_ ms: Int64) {
        wall += ms
        elapsed += ms
    }

    func restart(afterMs ms: Int64) {
        wall += ms
        elapsed = 1_000
        boot += 1
    }
}

func linkTests() {
    suite("Wi-Fi and Tailscale links")

    test("knows Tailscale's range") {
        for ip in ["100.64.0.0", "100.100.100.100", "100.127.255.255"] {
            expect(NetAddress.isTailscaleIp(ip), ip)
        }
        for ip in ["100.63.255.255", "100.128.0.0", "192.168.1.1", "10.0.0.1", "100.64.0",
                   "100.64.0.256", "", "fd7a:115c:a1e0::1", "phone.ts.net"] {
            expect(!NetAddress.isTailscaleIp(ip), ip)
        }
    }

    test("knows home networks") {
        for ip in ["10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.1.20"] {
            expect(NetAddress.isPrivateLanIp(ip), ip)
        }
        for ip in ["172.15.0.1", "172.32.0.1", "192.169.1.1", "8.8.8.8", "127.0.0.1", "100.64.0.1",
                   "192.168.1", "192.168.1.999", ""] {
            expect(!NetAddress.isPrivateLanIp(ip), ip)
        }
    }

    test("accepts names and addresses a person would type, and nothing else") {
        for host in ["", "phone.tailnet.ts.net", "find-n5", "100.101.1.2", "192.168.1.30",
                     "fd7a:115c:a1e0::1", "::1", "::ffff:192.168.1.30", "phone.local."] {
            expectNil(NetAddress.hostError(host), host)
        }
        for host in ["1.2.3", "300.1.1.1", "has space", "http://phone", "phone:47831",
                     "cafe:47831", ":", "::::", "fd7a::1::2", "99999::1", "-phone",
                     "a..b", String(repeating: "a", count: 254)] {
            expect(NetAddress.hostError(host) != nil, host)
        }
    }

    test("writes Bluetooth addresses the way Android does") {
        expectEqual(NetAddress.normalizeMac(" aa-bb-cc-dd-ee-02\n"), phoneMac)
        expectEqual(NetAddress.normalizeMac(phoneMac), phoneMac)
        expectEqual(NetAddress.normalizeMac(""), "")
    }

    test("dials the typed address first and each address once") {
        var link = WifiLink()
        expect(link.hosts.isEmpty && !link.isSynced && !link.isUsable)
        link.tailscaleIp = "100.101.1.2"
        link.lanIp = "192.168.1.30"
        link.customHost = "find.tail.ts.net"
        expectEqual(link.hosts, ["find.tail.ts.net", "192.168.1.30", "100.101.1.2"])
        link.customHost = "100.101.1.2"
        expectEqual(link.hosts, ["100.101.1.2", "192.168.1.30"])
        // Addresses alone open nothing: it takes a key both sides confirmed.
        expect(!link.isUsable)
        link.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
        expect(!link.isSynced)
        link.syncedAtMs = now
        expect(link.isSynced && link.isUsable)
        link.key = "short"
        expect(!link.isSynced)
    }

    test("remembers where an answer really came from") {
        var link = WifiLink()
        link.noteAddress("192.168.1.77")
        link.noteAddress("100.99.9.9")
        expectEqual(link.hosts, ["192.168.1.77", "100.99.9.9"])
        link.noteAddress("8.8.8.8")
        link.noteAddress("127.0.0.1")
        link.noteAddress("")
        expectEqual(link.hosts, ["192.168.1.77", "100.99.9.9"])
        link.noteAddress("10.0.0.5")
        expectEqual(link.lanIp, "10.0.0.5")
    }

    test("a sync message carries everything, in Android's format") {
        let key = WifiCrypto.encodeKey(WifiCrypto.newKey())
        let line = WifiSync.format(.init(key: key, mac: "aa-bb-cc-dd-ee-01", peerMac: phoneAddress,
                                         name: "Mac \"Ñ\"", tailscaleIp: "100.101.1.1",
                                         lanIp: "192.168.1.20"))
        expect(line.hasPrefix("WIFI_SYNC:{"))
        expect(!line.contains("\n"))
        let message = try unwrap(WifiSync.parse(line))
        expectEqual(message.key, key)
        expectEqual(message.mac, macMac)
        expectEqual(message.peerMac, phoneMac)
        expectEqual(message.name, "Mac \"Ñ\"")
        expectEqual(message.tailscaleIp, "100.101.1.1")
        expectEqual(message.lanIp, "192.168.1.20")
        expectEqual(message.port, 47831)
        // Exactly the keys WifiPeerStore.parseSync reads.
        let json = try unwrap(try JSONSerialization.jsonObject(
            with: Data(line.dropFirst("WIFI_SYNC:".count).utf8)) as? [String: Any])
        expectEqual(json.keys.sorted(), ["key", "lanIp", "mac", "name", "peerMac", "port",
                                         "tailscaleIp"])
        expectEqual(json["port"] as? Int, 47831)
    }

    test("parses what a phone sends and drops what makes no sense") {
        let key = WifiCrypto.encodeKey(WifiCrypto.newKey())
        // As org.json writes it on a phone, slashes escaped.
        let fromPhone = "WIFI_SYNC:{\"key\":\"\(key.replacingOccurrences(of: "/", with: "\\/"))\","
            + "\"mac\":\"\",\"peerMac\":\"AA:BB:CC:DD:EE:01\",\"name\":\"S24\","
            + "\"tailscaleIp\":\"8.8.8.8\",\"lanIp\":\"100.64.0.1\",\"port\":0}\n"
        let message = try unwrap(WifiSync.parse(fromPhone))
        expectEqual(message.key, key)
        expectEqual(message.mac, "")
        expectEqual(message.peerMac, macMac)
        // Odd addresses are dropped, not fatal, and a port out of range becomes the usual one.
        expectEqual(message.tailscaleIp, "")
        expectEqual(message.lanIp, "")
        expectEqual(message.port, 47831)
        for line in ["", "WIFI_SYNC:", "WIFI_SYNC:{}", "WIFI_SYNC:{\"key\":\"short\"}",
                     "WIFI_SYNC:[1]", "ERR:WIFI_SYNC", "ERR:UNKNOWN_COMMAND", "ERR:HOST_DISABLED",
                     "STATUS:{\"key\":\"\(key)\"}"] {
            expectNil(WifiSync.parse(line), line)
        }
    }

    test("names are made safe to show in a notification") {
        expectEqual(WifiSync.clean("  Bruno's\nMac\u{202E}Book\t ", max: 60), "Bruno's Mac Book")
        expectEqual(WifiSync.clean(String(repeating: "a", count: 61), max: 60),
                    String(repeating: "a", count: 59) + "…")
        // Never cut through an emoji.
        let clipped = WifiSync.clean(String(repeating: "a", count: 58) + "📱📱", max: 60)
        expectEqual(clipped, String(repeating: "a", count: 58) + "…")
        expectEqual(WifiSync.clean(String(repeating: "a", count: 60), max: 60).count, 60)
    }

    test("both sides agree on the smaller key, whoever starts") {
        let small = "AAAA" + WifiCrypto.encodeKey(WifiCrypto.newKey()).dropFirst(4)
        let large = "zzzz" + WifiCrypto.encodeKey(WifiCrypto.newKey()).dropFirst(4)
        expectEqual(WifiSync.agreeOnKey(mine: small, theirs: large), small)
        expectEqual(WifiSync.agreeOnKey(mine: large, theirs: small), small)
        expectEqual(WifiSync.agreeOnKey(mine: "", theirs: large), large)
        expectEqual(WifiSync.agreeOnKey(mine: "garbage", theirs: large), large)
        expectEqual(WifiSync.agreeOnKey(mine: small, theirs: small), small)
        // Compared as Java compares strings, where "+" and "/" and digits come before letters.
        let plus = "+" + small.dropFirst()
        expectEqual(WifiSync.agreeOnKey(mine: small, theirs: plus), plus)
    }

    test("a first sync gives the Mac the key, its own address and the phone's addresses") {
        var link = WifiLink()
        let line = WifiSync.begin(&link, phoneAddress: phoneAddress, localName: "Bruno's Mac")
        let sent = try unwrap(WifiSync.parse(line))
        expectEqual(sent.key, link.key)
        expectEqual(sent.peerMac, phoneMac, "how the phone learns its own address")
        expectEqual(sent.mac, "", "the Mac doesn't know its own address yet")
        expectEqual(sent.name, "Bruno's Mac")
        expectEqual(sent.tailscaleIp + sent.lanIp, "", "the Mac listens on no port")
        expect(sent.clientOnly, "the Mac marks itself client-only so Android skips relay prompts")
        expect(!link.isSynced)

        let answer = try unwrap(phoneAnswer(to: line))
        expect(WifiSync.finish(&link, reply: answer.reply, nowMs: now))
        expect(link.isSynced && link.isUsable)
        expectEqual(link.key, answer.key)
        expectEqual(link.selfMac, macMac)
        expectEqual(link.name, "S24 \"Ñ\"")
        expectEqual(link.hosts, ["192.168.1.30", "100.101.1.2"])
        expectEqual(link.port, 47831)
        expectEqual(link.syncedAtMs, now)

        // From then on the Mac says who it is.
        let again = try unwrap(WifiSync.parse(
            WifiSync.begin(&link, phoneAddress: phoneAddress, localName: "Bruno's Mac")))
        expectEqual(again.mac, macMac)
        expectEqual(again.key, answer.key)
    }

    test("a phone that kept an older key and a Mac that lost its own still end up agreeing") {
        let phoneKey = "AAAA" + WifiCrypto.encodeKey(WifiCrypto.newKey()).dropFirst(4)
        var link = WifiLink()
        link.key = "zzzz" + WifiCrypto.encodeKey(WifiCrypto.newKey()).dropFirst(4)
        let line = WifiSync.begin(&link, phoneAddress: phoneAddress, localName: "Mac")
        let answer = try unwrap(phoneAnswer(to: line, phoneKey: phoneKey))
        expect(WifiSync.finish(&link, reply: answer.reply, nowMs: now))
        expectEqual(link.key, phoneKey)
        expectEqual(answer.key, phoneKey)
    }

    test("a sync keeps the typed address and the last known ones") {
        var link = WifiLink()
        link.customHost = "find.tail.ts.net"
        link.lanIp = "192.168.1.30"
        let line = WifiSync.begin(&link, phoneAddress: phoneAddress, localName: "Mac")
        // An empty address means "not connected right now", so the last one is still the best.
        let answer = try unwrap(phoneAnswer(to: line, tailscaleIp: "100.101.1.2", lanIp: ""))
        expect(WifiSync.finish(&link, reply: answer.reply, nowMs: now))
        expectEqual(link.hosts, ["find.tail.ts.net", "192.168.1.30", "100.101.1.2"])
    }

    test("a phone that can't sync leaves the link closed") {
        var link = WifiLink()
        _ = WifiSync.begin(&link, phoneAddress: phoneAddress, localName: "Mac")
        for reply in ["ERR:UNKNOWN_COMMAND", "ERR:WIFI_SYNC", "ERR:HOST_DISABLED", ""] {
            expect(!WifiSync.finish(&link, reply: reply, nowMs: now), reply)
        }
        expect(!link.isSynced && !link.isUsable)
        expect(WifiCrypto.decodeKey(link.key) != nil, "the key is kept for the next try")
    }

    test("a phone has to look unpaired twice, some time apart, before its key goes") {
        var watch = UnpairWatch()
        expect(!watch.confirm("a", nowMs: 1_000), "never on the first look")
        expect(!watch.confirm("a", nowMs: 15_999), "too soon to be sure")
        expect(watch.confirm("a", nowMs: 16_000))
        expect(!watch.confirm("a", nowMs: 17_000), "starts over once it is settled")

        expect(!watch.confirm("b", nowMs: 0))
        watch.paired("b")
        expect(!watch.confirm("b", nowMs: 60_000), "it was seen paired in between")

        expect(!watch.confirm("c", nowMs: 0))
        expect(!watch.confirm("c", nowMs: 5 * 60_000 + 1), "the first look is too old to build on")
        expect(watch.confirm("c", nowMs: 5 * 60_000 + 20_000))

        expect(!watch.confirm("d", nowMs: 100_000))
        watch.reset()
        expect(!watch.confirm("d", nowMs: 200_000), "Bluetooth went off in between")
        expect(!watch.confirm("e", nowMs: 50_000))
        expect(!watch.confirm("e", nowMs: 10_000), "a clock that went backwards proves nothing")
    }

    suite("PhoneStore")

    test("keeps links across launches, with the key in the secret store and nothing else") {
        try withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            let store = PhoneStore(defaults: defaults, secrets: secrets)
            store.pin(Phone(address: phoneAddress, name: "S24"))
            expect(!store.link(for: phoneAddress).isSynced)
            expect(store.syncedPhones.isEmpty)

            var line = ""
            store.updateLink(phoneAddress) {
                line = WifiSync.begin(&$0, phoneAddress: phoneAddress, localName: "Mac")
            }
            let answer = try unwrap(phoneAnswer(to: line))
            let saved = store.updateLink(phoneAddress) {
                _ = WifiSync.finish(&$0, reply: answer.reply, nowMs: now)
                $0.customHost = "find.tail.ts.net"
            }
            expect(saved.isSynced)
            expectEqual(secrets.keys, [phoneAddress: answer.key])
            let onDisk = defaults.dictionaryRepresentation().description
            expect(!onDisk.contains(answer.key), "the key must not be in the preferences")
            expect(onDisk.contains("192.168.1.30"))

            let relaunched = PhoneStore(defaults: defaults, secrets: secrets)
            expectEqual(relaunched.link(for: phoneAddress), saved)
            expectEqual(relaunched.link(for: phoneAddress).hosts,
                        ["find.tail.ts.net", "192.168.1.30", "100.101.1.2"])
            expectEqual(relaunched.syncedPhones.map(\.address), [phoneAddress])
            _ = relaunched.link(for: phoneAddress)
            expectEqual(secrets.loads, 2, "each launch asks the keychain once")
        }
    }

    test("a lost key closes the link until the next sync") {
        withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            let store = PhoneStore(defaults: defaults, secrets: secrets)
            store.pin(Phone(address: phoneAddress, name: "S24"))
            store.updateLink(phoneAddress) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.syncedAtMs = now
                $0.lanIp = "192.168.1.30"
            }
            expect(store.link(for: phoneAddress).isUsable)
            secrets.keys = [:]
            let relaunched = PhoneStore(defaults: defaults, secrets: secrets)
            expect(!relaunched.link(for: phoneAddress).isSynced)
            expectEqual(relaunched.link(for: phoneAddress).lanIp, "192.168.1.30")
        }
    }

    test("a transient keychain read failure never overwrites other phones' keys") {
        withFreshDefaults { defaults in
            let keyA = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let keyB = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let secrets = MemorySecrets()
            secrets.keys = [phoneAddress: keyA]
            secrets.unavailable = true

            let store = PhoneStore(defaults: defaults, secrets: secrets)
            expect(!store.link(for: phoneAddress).isSynced)
            store.updateLink("aa-bb-cc-dd-ee-03") {
                $0.key = keyB
                $0.syncedAtMs = now
            }
            expectEqual(secrets.saves, 0, "must not overwrite keychain while unreadable")
            expectEqual(secrets.keys, [phoneAddress: keyA], "existing key stays intact")
            expectEqual(store.link(for: "aa-bb-cc-dd-ee-03").key, keyB, "ephemeral key works")

            // Once the keychain unlocks, the next key write merges rather than wiping.
            secrets.unavailable = false
            let keyC = WifiCrypto.encodeKey(WifiCrypto.newKey())
            store.updateLink("aa-bb-cc-dd-ee-04") {
                $0.key = keyC
                $0.syncedAtMs = now
            }
            expectEqual(secrets.saves, 1)
            expectEqual(secrets.keys[phoneAddress], keyA)
            expectEqual(secrets.keys["aa-bb-cc-dd-ee-03"], keyB)
            expectEqual(secrets.keys["aa-bb-cc-dd-ee-04"], keyC)
        }
    }

    test("unpinning while keychain is unavailable deletes that key once keychain unlocks") {
        withFreshDefaults { defaults in
            let keyA = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let keyB = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let secrets = MemorySecrets()
            secrets.keys = [phoneAddress: keyA, "aa-bb-cc-dd-ee-03": keyB]
            secrets.unavailable = true

            let store = PhoneStore(defaults: defaults, secrets: secrets)
            expect(!store.link(for: phoneAddress).isSynced)
            // Unpin while keychain is still locked: records tombstone, does not overwrite keychain.
            store.unpin(phoneAddress)
            expectEqual(secrets.saves, 0)
            expectEqual(secrets.keys[phoneAddress], keyA)

            // Keychain unlocks; syncing a new phone merges the deletion tombstone too.
            secrets.unavailable = false
            let keyC = WifiCrypto.encodeKey(WifiCrypto.newKey())
            store.updateLink("aa-bb-cc-dd-ee-04") {
                $0.key = keyC
                $0.syncedAtMs = now
            }
            expectEqual(secrets.saves, 1)
            expectNil(secrets.keys[phoneAddress], "removed phone key must be deleted on merge")
            expectEqual(secrets.keys["aa-bb-cc-dd-ee-03"], keyB)
            expectEqual(secrets.keys["aa-bb-cc-dd-ee-04"], keyC)

            // Also verify direct unpin after unlock deletes immediately from keychain.
            let secrets2 = MemorySecrets()
            secrets2.keys = [phoneAddress: keyA, "aa-bb-cc-dd-ee-03": keyB]
            secrets2.unavailable = true
            let store2 = PhoneStore(defaults: MemoryDefaults(), secrets: secrets2)
            _ = store2.link(for: phoneAddress)
            secrets2.unavailable = false
            store2.unpin(phoneAddress)
            expectEqual(secrets2.saves, 1)
            expectNil(secrets2.keys[phoneAddress])
            expectEqual(secrets2.keys["aa-bb-cc-dd-ee-03"], keyB)

            // Cold store (no prior link(for:) read) unpinning while keychain is unavailable must
            // still record the deletion tombstone and remove the key once keychain unlocks.
            let secrets3 = MemorySecrets()
            secrets3.keys = [phoneAddress: keyA, "aa-bb-cc-dd-ee-03": keyB]
            secrets3.unavailable = true
            let coldStore = PhoneStore(defaults: MemoryDefaults(), secrets: secrets3)
            coldStore.unpin(phoneAddress)
            expectEqual(secrets3.saves, 0)
            expectEqual(secrets3.keys[phoneAddress], keyA)
            secrets3.unavailable = false
            coldStore.updateLink("aa-bb-cc-dd-ee-04") {
                $0.key = keyC
                $0.syncedAtMs = now
            }
            expectEqual(secrets3.saves, 1)
            expectNil(secrets3.keys[phoneAddress], "cold unpin tombstone must delete key on merge")
            expectEqual(secrets3.keys["aa-bb-cc-dd-ee-03"], keyB)
            expectEqual(secrets3.keys["aa-bb-cc-dd-ee-04"], keyC)
        }
    }

    test("removing a phone from the menu forgets its key, addresses and timer") {
        withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            let store = PhoneStore(defaults: defaults, secrets: secrets)
            store.pin(Phone(address: phoneAddress, name: "S24"))
            store.pin(Phone(address: "aa-bb-cc-dd-ee-03", name: "Flip"))
            for address in [phoneAddress, "aa-bb-cc-dd-ee-03"] {
                store.updateLink(address) {
                    $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                    $0.syncedAtMs = now
                    $0.lanIp = "192.168.1.30"
                }
                store.setOffTimer(now + 60_000, for: address)
            }
            store.unpin(phoneAddress)
            expectEqual(store.link(for: phoneAddress), WifiLink())
            expectEqual(Array(secrets.keys.keys), ["aa-bb-cc-dd-ee-03"])
            expectEqual(store.offTimers, ["aa-bb-cc-dd-ee-03": now + 60_000])
            expect(store.isHidden(phoneAddress) && !store.isPinned(phoneAddress))
            expectEqual(store.pinned.map(\.name), ["Flip"])
            expect(store.link(for: "aa-bb-cc-dd-ee-03").isUsable)
        }
    }

    test("turn-off timers are kept per phone") {
        withFreshDefaults { defaults in
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets())
            expect(store.offTimers.isEmpty)
            store.setOffTimer(now + 30 * 60_000, for: "a")
            store.setOffTimer(now + 60 * 60_000, for: "b")
            store.setOffTimer(now + 45 * 60_000, for: "a")
            expectEqual(PhoneStore(defaults: defaults, secrets: MemorySecrets()).offTimers,
                        ["a": now + 45 * 60_000, "b": now + 60 * 60_000])
            store.setOffTimer(nil, for: "a")
            expectEqual(store.offTimers, ["b": now + 60 * 60_000])
        }
    }

    test("changing the Mac's clock neither drops nor delays a turn-off timer") {
        for change in [-3 * 60, -10, 6, 3 * 60] as [Int64] {
            withFreshDefaults { defaults in
                let mac = FakeMac()
                let store = PhoneStore(defaults: defaults, secrets: MemorySecrets(), clock: mac.clock)
                store.startOffTimer(afterMs: 30 * 60_000, for: "a")
                mac.pass(20 * 60_000)
                mac.wall += change * 60_000
                expectEqual(store.offTimerLeftMs("a"), 10 * 60_000, "\(change) min")
                mac.pass(10 * 60_000)
                expectEqual(store.offTimerDelayMs("a"), 0, "\(change) min")
                // Relaunched without a restart of the Mac.
                let relaunched = PhoneStore(defaults: defaults, secrets: MemorySecrets(),
                                            clock: mac.clock)
                expectEqual(relaunched.resumeOffTimer("a"), 0, "\(change) min")
            }
        }
    }

    test("a turn-off timer counts the time the Mac sleeps") {
        withFreshDefaults { defaults in
            let mac = FakeMac()
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets(), clock: mac.clock)
            // Asleep from the 5th minute to the 25th, with the clock corrected on wake-up.
            store.startOffTimer(afterMs: 30 * 60_000, for: "a")
            mac.pass(25 * 60_000)
            mac.wall += 7 * 60_000
            expectEqual(store.resumeOffTimer("a"), 5 * 60_000)
            // Asleep past the end: sent when that is recent, dropped from five minutes on.
            mac.pass(9 * 60_000)
            expectEqual(store.resumeOffTimer("a"), 0)
            expectEqual(store.offTimerLeftMs("a"), -4 * 60_000, "waking up doesn't make it younger")
            mac.pass(60_000)
            expectNil(store.resumeOffTimer("a"))
            expectEqual(store.offTimerDelayMs("a", graceMs: 10_000), 0,
                        "held for the radios to come back")
            mac.pass(10_000)
            expectNil(store.offTimerDelayMs("a", graceMs: 10_000))
        }
    }

    test("after a restart of the Mac its clock counts, and then no longer") {
        withFreshDefaults { defaults in
            let mac = FakeMac()
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets(), clock: mac.clock)
            store.startOffTimer(afterMs: 30 * 60_000, for: "a")
            store.startOffTimer(afterMs: 5 * 60_000, for: "late")
            mac.restart(afterMs: 10 * 60_000)
            let relaunched = PhoneStore(defaults: defaults, secrets: MemorySecrets(),
                                        clock: mac.clock)
            expectEqual(relaunched.resumeOffTimer("a"), 20 * 60_000)
            expectNil(relaunched.resumeOffTimer("late"))
            mac.wall += 3 * 60 * 60_000
            expectEqual(relaunched.offTimerLeftMs("a"), 20 * 60_000)
        }
    }

    test("a timer saved by another version goes by the clock until it is picked up") {
        withFreshDefaults { defaults in
            let mac = FakeMac()
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets(), clock: mac.clock)
            store.startOffTimer(afterMs: 60 * 60_000, for: "a")
            // An older version, run in between, only writes this one.
            defaults.set(["a": NSNumber(value: mac.wall + 30 * 60_000)], forKey: "offTimers")
            expectEqual(store.resumeOffTimer("a"), 30 * 60_000)
            mac.wall += 60 * 60_000
            expectEqual(store.offTimerLeftMs("a"), 30 * 60_000)
            store.setOffTimer(nil, for: "a")
            expectNil(store.offTimerLeftMs("a"))
            expectNil(store.resumeOffTimer("a"))
            expectNil(store.offTimerDelayMs("a"))
        }
    }

    test("the Mac's own clocks are usable for a timer") {
        let clock = TimerClock.system
        expect(!clock.bootId().isEmpty)
        expectEqual(clock.bootId(), clock.bootId())
        let start = clock.elapsedMs()
        Thread.sleep(forTimeInterval: 0.05)
        let passed = clock.elapsedMs() - start
        expect(passed >= 49 && passed < 5_000, "\(passed) ms")
        expect(abs(clock.wallMs() - Clock.nowMs()) < 5_000)
    }

    test("clamps an out-of-range persisted port back to the default") {
        withFreshDefaults { defaults in
            defaults.set([phoneAddress: ["port": 0, "lanIp": "192.168.1.30"]], forKey: "wifiLinks")
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets())
            expectEqual(store.link(for: phoneAddress).port, WifiLink.defaultPort)
            defaults.set([phoneAddress: ["port": 99999]], forKey: "wifiLinks")
            expectEqual(store.link(for: phoneAddress).port, WifiLink.defaultPort)
        }
    }

    test("recovers saved keys on reloadKeysIfUnavailable once keychain unlocks and merges pending edits") {
        withFreshDefaults { defaults in
            let keyA = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let keyB = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let keyC = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let secrets = MemorySecrets()
            secrets.keys = [phoneAddress: keyA, "aa-bb-cc-dd-ee-03": keyB]
            secrets.unavailable = true

            let store = PhoneStore(defaults: defaults, secrets: secrets)
            store.pin(Phone(address: phoneAddress, name: "S24"))
            store.updateLink(phoneAddress) { $0.syncedAtMs = now; $0.lanIp = "192.168.1.30" }
            // Launch read sees locked keychain.
            expect(!store.link(for: phoneAddress).isSynced)
            expect(!store.reloadKeysIfUnavailable(), "still locked")

            // Perform both a deletion and an addition while locked.
            store.unpin("aa-bb-cc-dd-ee-03")
            store.updateLink("aa-bb-cc-dd-ee-04") { $0.key = keyC; $0.syncedAtMs = now }
            expectEqual(secrets.saves, 0)

            // Keychain unlocks; reloadKeysIfUnavailable recovers keyA and flushes pending edits.
            secrets.unavailable = false
            expect(store.reloadKeysIfUnavailable())
            expect(store.link(for: phoneAddress).isSynced)
            expectEqual(store.link(for: phoneAddress).key, keyA)
            expectEqual(store.link(for: "aa-bb-cc-dd-ee-04").key, keyC)
            expectNil(secrets.keys["aa-bb-cc-dd-ee-03"])
            expectEqual(secrets.keys[phoneAddress], keyA)
            expectEqual(secrets.keys["aa-bb-cc-dd-ee-04"], keyC)
            expectEqual(secrets.saves, 1)

            // Subsequent reload is a no-op once keys are cached.
            let loadsAfter = secrets.loads
            expect(!store.reloadKeysIfUnavailable())
            expectEqual(secrets.loads, loadsAfter)
        }
    }

    test("areKeysUnavailable tracks locked keychain state and hostError rejects trailing newlines") {
        expect(NetAddress.hostError("phone.tailnet.ts.net\n") != nil)
        expect(NetAddress.hostError("100.101.1.2\n") != nil)
        withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            secrets.keys = [phoneAddress: WifiCrypto.encodeKey(WifiCrypto.newKey())]
            secrets.unavailable = true
            let store = PhoneStore(defaults: defaults, secrets: secrets)
            store.updateLink(phoneAddress) { $0.syncedAtMs = now; $0.lanIp = "192.168.1.30" }
            expect(!store.link(for: phoneAddress).isUsable)
            expect(store.areKeysUnavailable)
            secrets.unavailable = false
            expect(store.reloadKeysIfUnavailable())
            expect(!store.areKeysUnavailable)
            expect(store.link(for: phoneAddress).isUsable)
        }
    }

    test("PhoneStore retains pending key changes when saveKeys fails and retries on next reload") {
        withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            let keyA = WifiCrypto.encodeKey(WifiCrypto.newKey())
            let keyB = WifiCrypto.encodeKey(WifiCrypto.newKey())
            secrets.keys = [phoneAddress: keyA]
            let store = PhoneStore(defaults: defaults, secrets: secrets)
            expectEqual(store.link(for: phoneAddress).key, keyA)

            // Keychain write fails mid-session.
            secrets.failSaves = true
            store.updateLink("aa-bb-cc-dd-ee-05") { $0.key = keyB; $0.syncedAtMs = now }
            expect(store.areKeysUnavailable)
            expectNil(secrets.keys["aa-bb-cc-dd-ee-05"])
            expectEqual(store.link(for: phoneAddress).key, keyA, "a failed write costs no link")
            expectEqual(store.link(for: "aa-bb-cc-dd-ee-05").key, keyB)

            // Readable but still not writable: everything keeps working from memory.
            expect(!store.reloadKeysIfUnavailable())
            expectEqual(store.link(for: phoneAddress).key, keyA)
            expectEqual(store.link(for: "aa-bb-cc-dd-ee-05").key, keyB)
            store.removeLink("aa-bb-cc-dd-ee-05")
            expectEqual(store.link(for: "aa-bb-cc-dd-ee-05").key, "", "a removal holds as well")
            store.updateLink("aa-bb-cc-dd-ee-05") { $0.key = keyB; $0.syncedAtMs = now }

            // Once Keychain accepts writes again, reloadKeysIfUnavailable persists keyB without losing keyA.
            secrets.failSaves = false
            expect(store.reloadKeysIfUnavailable())
            expect(!store.areKeysUnavailable)
            expectEqual(secrets.keys[phoneAddress], keyA)
            expectEqual(secrets.keys["aa-bb-cc-dd-ee-05"], keyB)
        }
    }
}
