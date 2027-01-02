// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// In-memory Bluetooth session mock for deterministic queue & PhoneCourier tests.
private final class MockBluetoothSession: BluetoothSession {
    let address: String
    let line: String
    private var completion: ((any BluetoothSession, LinkResult) -> Void)?
    private(set) var started = false
    private(set) var cancelled = false

    init(address: String, line: String,
         completion: @escaping (any BluetoothSession, LinkResult) -> Void) {
        self.address = address
        self.line = line
        self.completion = completion
    }

    func start() { started = true }

    func cancel() {
        cancelled = true
        completion = nil
    }

    func complete(_ result: LinkResult) {
        guard let cb = completion else { return }
        completion = nil
        DispatchQueue.main.async { cb(self, result) }
    }
}

/// Pumps the main RunLoop until `predicate` becomes true or `timeout` elapses.
private func waitOnMain(timeout: TimeInterval = 2.0, _ predicate: () -> Bool) -> Bool {
    let deadline = Date(timeIntervalSinceNow: timeout)
    while !predicate(), Date() < deadline {
        RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.005))
    }
    return predicate()
}

func courierTests() {
    suite("BluetoothLink, PhoneCourier & MenuStyle")

    let addrA = "aa-bb-cc-dd-ee-01"
    let addrB = "aa-bb-cc-dd-ee-02"
    let now: Int64 = 1_780_000_000_000

    test("BluetoothLink.promote preempts a background poll to another phone and runs next") {
        var sessions: [MockBluetoothSession] = []
        let bt = BluetoothLink { address, line, completion in
            let s = MockBluetoothSession(address: address, line: line, completion: completion)
            sessions.append(s)
            return s
        }

        var gotA: LinkResult?
        var gotB: LinkResult?
        _ = bt.send("STATUS", to: addrA, priority: .background) { gotA = $0 }
        let ticketB = bt.send("STATUS", to: addrB, priority: .background) { gotB = $0 }

        expectEqual(sessions.count, 1)
        expectEqual(sessions[0].address, addrA)
        expect(sessions[0].started)

        bt.promote(ticketB)
        expect(sessions[0].cancelled, "background session for phone A must be preempted")
        expect(waitOnMain { sessions.count == 2 }, "promoted phone B must start after close hop")
        expectEqual(sessions[1].address, addrB)

        sessions[1].complete(.success("STATUS:{}"))
        expect(waitOnMain { gotB != nil && sessions.count == 3 }, "phone A re-runs after B")
        expectEqual(sessions[2].address, addrA)

        sessions[2].complete(.success("STATUS:{}"))
        expect(waitOnMain { gotA != nil })
    }

    test("PhoneCourier settles HOTSPOT_ON immediately on Wi-Fi and cancels Bluetooth") {
        withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            let store = PhoneStore(defaults: defaults, secrets: secrets)
            store.pin(Phone(address: addrA, name: "S24"))
            store.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.lanIp = "192.168.1.30"
                $0.syncedAtMs = now
            }

            var btSessions: [MockBluetoothSession] = []
            let bt = BluetoothLink { address, line, completion in
                let s = MockBluetoothSession(address: address, line: line, completion: completion)
                btSessions.append(s)
                return s
            }
            var wifiCancelled = false
            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: bt,
                headStart: 0.02, nearGrace: 0.4, longestHold: 1.0,
                isPairedCheck: { _ in true },
                wifiRunner: { _, _, _, _, _, _, completion in
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.01) {
                        completion(WifiTransport.Reply(payload: "OK:HOTSPOT_ON",
                                                       remoteIp: "192.168.1.30"))
                    }
                    return { wifiCancelled = true }
                })
            courier.bluetoothChanged(isOn: true)

            var result: DeliveryResult?
            let started = courier.send("HOTSPOT_ON", to: addrA, priority: .user) { result = $0 }
            expect(started)
            // Duplicate while in flight is rejected.
            expect(!courier.send("HOTSPOT_ON", to: addrA, priority: .user) { _ in })

            let t0 = Date()
            expect(waitOnMain(timeout: 0.25) { result != nil },
                   "state-changing HOTSPOT_ON must not wait for nearGrace")
            let elapsed = Date().timeIntervalSince(t0)
            expect(elapsed < 0.25, "expected immediate settle, took \(elapsed)s")
            if case .success(let delivery)? = result {
                expectEqual(delivery.reply, "OK:HOTSPOT_ON")
                expectEqual(delivery.route, .lan)
            } else {
                expect(false, "expected success delivery")
            }
            expect(btSessions.first?.cancelled == true, "pending Bluetooth must be cancelled")
            expect(wifiCancelled == false)
        }
    }

    test("PhoneCourier holds Wi-Fi STATUS for nearGrace so Bluetooth proximity wins") {
        withFreshDefaults { defaults in
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets())
            store.pin(Phone(address: addrA, name: "S24"))
            store.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.lanIp = "192.168.1.30"
                $0.syncedAtMs = now
            }

            var btSessions: [MockBluetoothSession] = []
            let bt = BluetoothLink { address, line, completion in
                let s = MockBluetoothSession(address: address, line: line, completion: completion)
                btSessions.append(s)
                return s
            }
            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: bt,
                headStart: 0.01, nearGrace: 0.25, longestHold: 0.5,
                isPairedCheck: { _ in true },
                wifiRunner: { _, _, _, _, _, _, completion in
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.01) {
                        completion(WifiTransport.Reply(payload: "STATUS:{}",
                                                       remoteIp: "192.168.1.30"))
                    }
                    return {}
                })
            courier.bluetoothChanged(isOn: true)

            var result: DeliveryResult?
            courier.send("STATUS", to: addrA, priority: .background) { result = $0 }
            // Wait past Wi-Fi reply (0.02s) but before nearGrace (0.25s).
            _ = waitOnMain(timeout: 0.06) { false }
            expectNil(result, "STATUS over Wi-Fi should be held while Bluetooth is still trying")

            // Bluetooth answers within nearGrace -> wins with .bluetooth route.
            btSessions.first?.complete(.success("STATUS:{}"))
            expect(waitOnMain(timeout: 0.5) { result != nil })
            if case .success(let delivery)? = result {
                expectEqual(delivery.route, .bluetooth)
            } else {
                expect(false, "expected bluetooth delivery")
            }
        }
    }

    test("PhoneCourier routes to Wi-Fi when Bluetooth is off and fails .bluetoothOff when unsynced") {
        withFreshDefaults { defaults in
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets())
            store.pin(Phone(address: addrA, name: "Synced"))
            store.pin(Phone(address: addrB, name: "Unsynced"))
            store.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.tailscaleIp = "100.101.1.2"
                $0.syncedAtMs = now
            }

            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: BluetoothLink(),
                isPairedCheck: { _ in true },
                wifiRunner: { _, _, _, payload, _, _, completion in
                    DispatchQueue.main.async {
                        completion(WifiTransport.Reply(payload: "OK:" + payload,
                                                       remoteIp: "100.101.1.2"))
                    }
                    return {}
                })
            courier.bluetoothChanged(isOn: false)

            var resA: DeliveryResult?
            var resB: DeliveryResult?
            courier.send("HOTSPOT_ON", to: addrA, priority: .user) { resA = $0 }
            courier.send("HOTSPOT_ON", to: addrB, priority: .user) { resB = $0 }

            expect(waitOnMain { resA != nil && resB != nil })
            if case .success(let d)? = resA {
                expectEqual(d.route, .tailscale)
            } else {
                expect(false, "synced phone should succeed over Tailscale with Bluetooth off")
            }
            if case .failure(let err)? = resB {
                expectEqual(err, .bluetoothOff)
            } else {
                expect(false, "unsynced phone should fail .bluetoothOff")
            }
        }
    }

    test("PhoneCourier willSleep cancels active user commands and locked keychain skips auto-sync") {
        withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            secrets.keys = [addrA: WifiCrypto.encodeKey(WifiCrypto.newKey())]
            secrets.unavailable = true
            let store = PhoneStore(defaults: defaults, secrets: secrets)
            store.pin(Phone(address: addrA, name: "S24"))
            // Trigger initial keychain read so areKeysUnavailable becomes true.
            _ = store.link(for: addrA)
            expect(store.areKeysUnavailable)

            var btSessions: [MockBluetoothSession] = []
            let bt = BluetoothLink { address, line, completion in
                let s = MockBluetoothSession(address: address, line: line, completion: completion)
                btSessions.append(s)
                return s
            }
            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: bt,
                isPairedCheck: { _ in true })
            courier.bluetoothChanged(isOn: true)

            // Bluetooth STATUS finishes while keychain is locked: must NOT trigger auto WIFI_SYNC.
            var statusDone = false
            courier.send("STATUS", to: addrA, priority: .background) { _ in statusDone = true }
            btSessions.first?.complete(.success("STATUS:{}"))
            expect(waitOnMain { statusDone })
            _ = waitOnMain(timeout: 0.05) { false }
            expectEqual(btSessions.count, 1, "locked keychain must not start auto WIFI_SYNC")

            // Active user command is cancelled cleanly by willSleep().
            var wakeCalled = false
            courier.send("HOTSPOT_ON", to: addrA, priority: .user) { _ in wakeCalled = true }
            expectEqual(btSessions.count, 2)
            courier.willSleep()
            expect(btSessions[1].cancelled, "willSleep must cancel active user commands too")
            btSessions[1].complete(.success("OK:HOTSPOT_ON"))
            _ = waitOnMain(timeout: 0.05) { false }
            expect(!wakeCalled, "cancelled pre-sleep command must not call back after sleep")
        }
    }

    test("MenuStyle.wrap wraps long notes cleanly while keeping paragraphs and long tokens intact") {
        expectEqual(MenuStyle.wrap("Short note", limit: 46), "Short note")
        let long = "Bluetooth is off. Only phones linked over Wi-Fi or Tailscale answer."
        let wrapped = MenuStyle.wrap(long, limit: 46)
        let lines = wrapped.components(separatedBy: "\n")
        expectEqual(lines.count, 2)
        expect(lines.allSatisfy { $0.count <= 46 }, wrapped)
        let host = "galaxy-s24-ultra-extra-long-hostname.tail12345.ts.net"
        expectEqual(MenuStyle.wrap(host, limit: 46), host)
        expectEqual(MenuStyle.wrap("First line\n\nSecond line", limit: 46),
                    "First line\n\nSecond line")
        let noBat = HostStatus(response: "STATUS:{\"host\":\"S24\",\"plan\":true,\"usage\":true,\"remGb\":10,\"totGb\":100,\"days\":5,\"bat\":-1}",
                               nowMs: now)!
        let vitals = MenuStyle.vitals(noBat, fresh: false, asOf: "10:15 AM")
        expectEqual(vitals?.string, "As of 10:15 AM")
    }

    test("PhoneCourier suppresses already-enqueued finish callbacks on willSleep and cancelAll") {
        withFreshDefaults { defaults in
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets())
            store.pin(Phone(address: addrA, name: "S24"))
            var btSessions: [MockBluetoothSession] = []
            let bt = BluetoothLink { address, line, completion in
                let s = MockBluetoothSession(address: address, line: line, completion: completion)
                btSessions.append(s)
                return s
            }
            let courier = PhoneCourier(store: store, localName: "Mac", bluetooth: bt,
                                       isPairedCheck: { _ in true })
            courier.bluetoothChanged(isOn: true)

            var called = false
            courier.send("STATUS", to: addrA, priority: .background) { _ in called = true }
            // Complete synchronously on main, then immediately call willSleep() before pumping RunLoop
            // so finish()'s enqueued DispatchQueue.main.async block is still pending.
            btSessions.first?.complete(.success("STATUS:{}"))
            _ = waitOnMain(timeout: 0.02) { btSessions.first?.cancelled == false }
            courier.willSleep()
            _ = waitOnMain(timeout: 0.06) { false }
            expect(!called, "willSleep must suppress already-enqueued finish callbacks")
            expectEqual(btSessions.count, 1, "willSleep must not spawn post-sleep WIFI_SYNC")
        }
    }

    test("PhoneCourier manual sync respects locked keychain and testLink checks pairing & updates IP") {
        withFreshDefaults { defaults in
            let secrets = MemorySecrets()
            secrets.unavailable = true
            let coldStore = PhoneStore(defaults: defaults, secrets: secrets)
            coldStore.pin(Phone(address: addrA, name: "S24"))
            var btCount = 0
            let bt = BluetoothLink { address, line, completion in
                btCount += 1
                return MockBluetoothSession(address: address, line: line, completion: completion)
            }
            let lockedCourier = PhoneCourier(store: coldStore, localName: "Mac", bluetooth: bt,
                                             isPairedCheck: { _ in true })
            lockedCourier.bluetoothChanged(isOn: true)
            var syncResult: Bool?
            lockedCourier.sync(addrA, priority: .user) { syncResult = $0 }
            expect(waitOnMain { syncResult != nil })
            expectEqual(syncResult, false)
            expectEqual(btCount, 0, "cold locked keychain must not start manual WIFI_SYNC")

            // testLink: unpaired phone with BT on does not dial; paired phone updates lanIp.
            secrets.unavailable = false
            let openStore = PhoneStore(defaults: defaults, secrets: MemorySecrets())
            openStore.pin(Phone(address: addrA, name: "S24"))
            openStore.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.tailscaleIp = "100.101.1.2"
                $0.syncedAtMs = now
            }
            var paired = false
            var probeCalls = 0
            let courier = PhoneCourier(
                store: openStore, localName: "Mac", bluetooth: BluetoothLink(),
                isPairedCheck: { _ in paired },
                probeRunner: { _, _, _, _, _, completion in
                    probeCalls += 1
                    DispatchQueue.main.async {
                        completion(WifiTransport.Probe(outcome: .answered, payload: "PONG:S24",
                                                       remoteIp: "192.168.1.44", roundTripMs: 9))
                    }
                    return {}
                })
            courier.bluetoothChanged(isOn: true)
            var testRes: (Bool, String)?
            courier.testLink(addrA) { testRes = ($0, $1) }
            expect(waitOnMain { testRes != nil })
            expectEqual(testRes?.0, false)
            expectEqual(probeCalls, 0, "unpaired phone must not be probed")

            paired = true
            testRes = nil
            courier.testLink(addrA) { testRes = ($0, $1) }
            expect(waitOnMain { testRes != nil })
            expectEqual(testRes?.0, true)
            expectEqual(probeCalls, 1)
            expectEqual(openStore.link(for: addrA).lanIp, "192.168.1.44")
        }
    }

    test("a phone found to be unpaired ends its running requests and tells every caller") {
        withFreshDefaults { defaults in
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets())
            store.pin(Phone(address: addrA, name: "S24"))
            store.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.lanIp = "192.168.1.30"
                $0.syncedAtMs = now
            }
            let bt = BluetoothLink { address, line, completion in
                MockBluetoothSession(address: address, line: line, completion: completion)
            }
            var paired = true
            var uptime: Int64 = 1_000_000
            var probeCancelled = false
            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: bt, headStart: 60,
                isPairedCheck: { _ in paired },
                probeRunner: { _, _, _, _, _, _ in { probeCancelled = true } },
                uptimeMs: { uptime })
            courier.bluetoothChanged(isOn: true)

            func isNotPaired(_ result: DeliveryResult?) -> Bool {
                if case .failure(.notPaired)? = result { return true }
                return false
            }
            var status: DeliveryResult?
            var tested: (ok: Bool, text: String)?
            var synced: Bool?
            courier.send("STATUS", to: addrA, priority: .background) { status = $0 }
            courier.testLink(addrA) { tested = ($0, $1) }
            courier.sync(addrA, priority: .user) { synced = $0 }

            // The first look that finds it unpaired decides nothing.
            paired = false
            var first: DeliveryResult?
            courier.send("RING", to: addrA, priority: .user) { first = $0 }
            expect(waitOnMain { first != nil })
            expect(isNotPaired(first))
            expect(status == nil && tested == nil && synced == nil)
            expect(!store.link(for: addrA).key.isEmpty)

            uptime += UnpairWatch.confirmMs + 1
            var second: DeliveryResult?
            courier.send("RING", to: addrA, priority: .user) { second = $0 }
            expect(waitOnMain { second != nil && status != nil && tested != nil && synced != nil })
            expect(isNotPaired(second) && isNotPaired(status))
            expectEqual(tested?.ok, false)
            expectEqual(tested?.text, LinkError.notPaired.message)
            expectEqual(synced, false)
            expect(probeCancelled)
            expect(store.link(for: addrA).key.isEmpty)
        }
    }

    /// A 30-minute timer that has just run out, with its turn-off on the way to the phone.
    /// `answer` is what the phone says over Wi-Fi, once the test has it answer.
    func withTurnOffUnderWay(
        _ body: (_ mac: FakeMac, _ store: PhoneStore, _ courier: PhoneCourier,
                 _ answer: @escaping (String?) -> Void, _ defaults: UserDefaults) -> Void) {
        withFreshDefaults { defaults in
            let mac = FakeMac()
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets(), clock: mac.clock)
            store.pin(Phone(address: addrA, name: "S24"))
            store.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.lanIp = "192.168.1.30"
                $0.syncedAtMs = now
            }
            var replies: [(WifiTransport.Reply?) -> Void] = []
            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: BluetoothLink(),
                isPairedCheck: { _ in true },
                wifiRunner: { _, _, _, _, _, _, completion in
                    replies.append(completion)
                    return {}
                })
            store.startOffTimer(afterMs: 30 * 60_000, for: addrA)
            mac.pass(30 * 60_000)
            expect(store.offTimerIsDue(addrA))
            courier.send("HOTSPOT_OFF", to: addrA, priority: .user) { _ in }
            expectEqual(replies.count, 1)
            body(mac, store, courier, { payload in
                replies[0](payload.map { WifiTransport.Reply(payload: $0, remoteIp: "192.168.1.30") })
            }, defaults)
        }
    }

    test("a turn-off cut short by sleep is sent again on wake-up, until it is five minutes late") {
        withTurnOffUnderWay { mac, store, courier, _, defaults in
            courier.willSleep()
            mac.pass(2 * 60_000)
            expectEqual(store.resumeOffTimer(addrA), 0)
            expect(store.offTimerIsDue(addrA, graceMs: 10_000))
            // Cut short once more, and the app quits this time.
            courier.send("HOTSPOT_OFF", to: addrA, priority: .user) { _ in }
            courier.willSleep()
            mac.pass(2 * 60_000)
            let relaunched = PhoneStore(defaults: defaults, secrets: MemorySecrets(),
                                        clock: mac.clock)
            expectEqual(relaunched.resumeOffTimer(addrA), 0)
            mac.pass(60_000)
            expectNil(relaunched.resumeOffTimer(addrA), "trying again doesn't make it younger")
            expect(!relaunched.offTimerIsDue(addrA))
            expectNil(relaunched.offTimers[addrA])
        }
    }

    test("a turn-off cut short by a restart of the Mac is sent again") {
        withTurnOffUnderWay { mac, _, _, _, defaults in
            mac.restart(afterMs: 60_000)
            let relaunched = PhoneStore(defaults: defaults, secrets: MemorySecrets(),
                                        clock: mac.clock)
            expectEqual(relaunched.resumeOffTimer(addrA), 0)
        }
    }

    test("a turn-off the phone answered is not sent again, even if sleep hides the answer") {
        for reply in ["OK:HOTSPOT_OFF", "ERR:HOST_DISABLED"] {
            withTurnOffUnderWay { mac, store, courier, answer, _ in
                answer(reply)
                // Before the answer has reached the menu.
                courier.willSleep()
                mac.pass(60_000)
                expectNil(store.resumeOffTimer(addrA), reply)
            }
        }
    }

    test("a turn-off that failed while the Mac was awake is reported and not sent again") {
        withTurnOffUnderWay { mac, store, courier, answer, _ in
            answer(nil)
            expect(waitOnMain { store.offTimers[addrA] == nil })
            courier.willSleep()
            mac.pass(60_000)
            expectNil(store.resumeOffTimer(addrA))
        }
    }

    test("waking a phone again drops a turn-off that was due, but not a timer still running") {
        for sleepsFirst in [false, true] {
            withTurnOffUnderWay { mac, store, courier, _, _ in
                if sleepsFirst {
                    courier.willSleep()
                    mac.pass(60_000)
                    expectEqual(store.resumeOffTimer(addrA), 0)
                }
                courier.send("HOTSPOT_ON", to: addrA, priority: .user) { _ in }
                courier.willSleep()
                mac.pass(60_000)
                expectNil(store.resumeOffTimer(addrA))

                store.startOffTimer(afterMs: 30 * 60_000, for: addrA)
                courier.send("HOTSPOT_ON", to: addrA, priority: .user) { _ in }
                expectEqual(store.offTimerLeftMs(addrA), 30 * 60_000)
            }
        }
    }

    test("the answer to an earlier turn-off leaves a timer set since alone") {
        withTurnOffUnderWay { _, store, courier, answer, _ in
            store.startOffTimer(afterMs: 30 * 60_000, for: addrA)
            answer("OK:HOTSPOT_OFF")
            courier.willSleep()
            expectEqual(store.offTimerLeftMs(addrA), 30 * 60_000)
        }
    }

    test("a sleep-interrupted turn-off retry skips turning off a hotspot enabled since on the phone") {
        withFreshDefaults { defaults in
            let mac = FakeMac()
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets(), clock: mac.clock)
            store.pin(Phone(address: addrA, name: "S24"))
            store.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.lanIp = "192.168.1.30"
                $0.syncedAtMs = now
            }
            var sent: [(payload: String, reqId: String?)] = []
            var pending: [(WifiTransport.Reply?) -> Void] = []
            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: BluetoothLink(),
                isPairedCheck: { _ in true },
                wifiRequestRunner: { _, _, _, payload, reqId, _, _, completion in
                    sent.append((payload, reqId))
                    pending.append(completion)
                    return {}
                })

            // Timer fires on time: sends HOTSPOT_OFF directly without an extra STATUS.
            store.startOffTimer(afterMs: 30 * 60_000, for: addrA)
            mac.pass(30 * 60_000)
            expect(store.offTimerIsDue(addrA))
            expect(courier.sendDueTurnOff(to: addrA) { _ in })
            expectEqual(sent.count, 1)
            expectEqual(sent[0].payload, "HOTSPOT_OFF")
            let firstReqId = sent[0].reqId
            expect(firstReqId != nil && !firstReqId!.isEmpty)

            // Mac sleeps before the phone answers; user turns hotspot on 1 min later; Mac wakes at 2 min.
            courier.willSleep()
            mac.pass(2 * 60_000)
            expectEqual(store.resumeOffTimer(addrA), 0)
            mac.pass(5_000)
            expect(store.offTimerIsDue(addrA, graceMs: 10_000))
            var outcome: TurnOffOutcome?
            expect(courier.sendDueTurnOff(to: addrA) { outcome = $0 })
            expectEqual(sent.count, 2)
            expectEqual(sent[1].payload, "STATUS", "overdue retry checks STATUS first")

            // Phone reports hotspot was turned on 65 s ago (< 125 s overdue): must NOT turn off.
            pending[1](WifiTransport.Reply(
                payload: "STATUS:{\"host\":\"S24\",\"bat\":80,\"onAge\":65000}",
                remoteIp: "192.168.1.30"))
            expect(waitOnMain { outcome != nil })
            if case .skippedTurnedOnSince(_, let status)? = outcome {
                expectEqual(status.hotspotOnAgeMs, 65_000)
            } else {
                expect(false, "expected skippedTurnedOnSince")
            }
            expectEqual(sent.count, 2, "must not send HOTSPOT_OFF after newer wake")
            expectNil(store.offTimers[addrA], "skipped timer is settled")
        }
    }

    test("a sleep-interrupted turn-off retry still sends HOTSPOT_OFF with the same request id when not turned on since") {
        withFreshDefaults { defaults in
            let mac = FakeMac()
            let store = PhoneStore(defaults: defaults, secrets: MemorySecrets(), clock: mac.clock)
            store.pin(Phone(address: addrA, name: "S24"))
            store.updateLink(addrA) {
                $0.key = WifiCrypto.encodeKey(WifiCrypto.newKey())
                $0.selfMac = "11:22:33:44:55:66"
                $0.lanIp = "192.168.1.30"
                $0.syncedAtMs = now
            }
            var sent: [(payload: String, reqId: String?)] = []
            var pending: [(WifiTransport.Reply?) -> Void] = []
            let courier = PhoneCourier(
                store: store, localName: "Mac", bluetooth: BluetoothLink(),
                isPairedCheck: { _ in true },
                wifiRequestRunner: { _, _, _, payload, reqId, _, _, completion in
                    sent.append((payload, reqId))
                    pending.append(completion)
                    return {}
                })

            store.startOffTimer(afterMs: 30 * 60_000, for: addrA)
            mac.pass(30 * 60_000)
            expect(store.offTimerIsDue(addrA))
            expect(courier.sendDueTurnOff(to: addrA) { _ in })
            let firstReqId = sent[0].reqId

            courier.willSleep()
            mac.pass(2 * 60_000)
            expectEqual(store.resumeOffTimer(addrA), 0)
            mac.pass(5_000)
            expect(store.offTimerIsDue(addrA, graceMs: 10_000))

            // Also simulate a concurrent readout STATUS poll already in flight at wake settle.
            var readoutReply: DeliveryResult?
            expect(courier.send("STATUS", to: addrA, priority: .background) { readoutReply = $0 })
            var outcome: TurnOffOutcome?
            expect(courier.sendDueTurnOff(to: addrA) { outcome = $0 })
            expectEqual(sent.count, 2, "must coalesce onto in-flight STATUS")
            expectEqual(sent[1].payload, "STATUS")

            // Phone reports hotspot was turned on 32 min ago (>= 125 s overdue): must turn off.
            pending[1](WifiTransport.Reply(
                payload: "STATUS:{\"host\":\"S24\",\"bat\":80,\"onAge\":1920000}",
                remoteIp: "192.168.1.30"))
            expect(waitOnMain { sent.count == 3 && readoutReply != nil })
            expectEqual(sent[2].payload, "HOTSPOT_OFF")
            expectEqual(sent[2].reqId, firstReqId, "retry reuses timer request id for EventDedupe")
            pending[2](WifiTransport.Reply(payload: "OK:HOTSPOT_OFF", remoteIp: "192.168.1.30"))
            expect(waitOnMain { outcome != nil })
            if case .sent(.success(let d))? = outcome {
                expectEqual(d.reply, "OK:HOTSPOT_OFF")
            } else {
                expect(false, "expected HOTSPOT_OFF success")
            }
            expectNil(store.offTimers[addrA])
        }
    }
}
