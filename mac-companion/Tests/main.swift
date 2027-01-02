// SPDX-License-Identifier: GPL-3.0-only
import Foundation

setvbuf(stdout, nil, _IOLBF, 0)

protocolTests()
wordingTests()
cryptoTests()
linkTests()
smartPickTests()
transportTests()
courierTests()
updateTests()
readoutTests()
interopTests()

print("\n\(TestKit.tests) tests, \(TestKit.checks) checks, \(TestKit.failures.count) failed"
    + (TestKit.skipped.isEmpty ? "" : ", \(TestKit.skipped.count) skipped"))
exit(TestKit.failures.isEmpty ? 0 : 1)
