// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// A few lines instead of XCTest, which needs Xcode; these tests build with the Command Line
/// Tools alone.
enum TestKit {
    static var tests = 0
    static var checks = 0
    static var failures: [String] = []
    static var skipped: [String] = []
    fileprivate static var current = ""

    static func fail(_ message: String, _ file: StaticString, _ line: UInt) {
        failures.append("\(current) (\(file):\(line)): \(message)")
    }
}

func suite(_ name: String) {
    print("\n\(name)")
}

func skip(_ name: String, because reason: String) {
    TestKit.skipped.append(name)
    print("  - \(name): skipped, \(reason)")
}

func test(_ name: String, _ body: () throws -> Void) {
    TestKit.tests += 1
    TestKit.current = name
    let before = TestKit.failures.count
    do {
        try body()
    } catch {
        TestKit.fail("threw \(error)", #fileID, #line)
    }
    print("  \(TestKit.failures.count == before ? "✓" : "✗") \(name)")
    for failure in TestKit.failures[before...] { print("      \(failure)") }
}

// Like XCTest's, these take expressions that may throw, and count a throw as a failure.

func expect(_ condition: @autoclosure () throws -> Bool,
            _ message: @autoclosure () -> String = "",
            file: StaticString = #fileID, line: UInt = #line) {
    TestKit.checks += 1
    do {
        if try !condition() { TestKit.fail("expected true. \(message())", file, line) }
    } catch {
        TestKit.fail("threw \(error). \(message())", file, line)
    }
}

func expectEqual<T: Equatable>(_ actual: @autoclosure () throws -> T,
                               _ expected: @autoclosure () throws -> T,
                               _ message: @autoclosure () -> String = "",
                               file: StaticString = #fileID, line: UInt = #line) {
    TestKit.checks += 1
    do {
        let (a, e) = (try actual(), try expected())
        if a != e { TestKit.fail("got \(a), expected \(e). \(message())", file, line) }
    } catch {
        TestKit.fail("threw \(error). \(message())", file, line)
    }
}

func expectNil<T>(_ value: @autoclosure () throws -> T?,
                  _ message: @autoclosure () -> String = "",
                  file: StaticString = #fileID, line: UInt = #line) {
    TestKit.checks += 1
    do {
        if let value = try value() {
            TestKit.fail("got \(value), expected nil. \(message())", file, line)
        }
    } catch {
        TestKit.fail("threw \(error). \(message())", file, line)
    }
}

/// Unwraps, or fails the test and throws so the rest of it is skipped.
func unwrap<T>(_ value: T?, _ message: @autoclosure () -> String = "",
               file: StaticString = #fileID, line: UInt = #line) throws -> T {
    TestKit.checks += 1
    guard let value else {
        TestKit.fail("got nil. \(message())", file, line)
        throw TestError.wasNil
    }
    return value
}

enum TestError: Error {
    case wasNil
}
