import Foundation
import Security

enum AppConfig {
    static var buildDescription: String {
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "unknown"
        return "ConnectAnytime iOS \(version) (build \(build))"
    }

    static let defaultServer = "vpn.shanghai.nyu.edu"
    static let tunnelBundleID = "com.muunkk.connectanytime.tunnel"
    /// Answer to Cisco's "Second Password" prompt; sends a Duo push.
    static let duoSecondPassword = "push"
    /// Start-tunnel option set by the app for user-initiated connects.
    static let manualStartKey = "manual"
    /// Control Center toggle identifier.
    static let controlKind = "com.muunkk.connectanytime.vpn"
}

/// The NetID password, shared between the app and the tunnel extension.
/// Readable after first unlock so auto-connect works with the phone locked.
enum SharedKeychain {
    static func read() -> String? { KeychainItem.read("nyu") }
    @discardableResult
    static func save(_ password: String) -> Bool { KeychainItem.save(password, as: "nyu") }
    static var hasPassword: Bool { read() != nil }
}

/// Whether you last turned the VPN off, from the app or Control Center. Until you
/// connect again, nothing turns auto-connect back on. Shared so the app can't undo a
/// Control Center Disconnect (or the reverse); in the Keychain because there's no
/// shared app group.
enum ConnectIntent {
    static var disconnected: Bool { KeychainItem.read("disconnected") != nil }
    static func set(disconnected: Bool) {
        guard disconnected != self.disconnected else { return }
        if disconnected { KeychainItem.save("1", as: "disconnected") } else { KeychainItem.delete("disconnected") }
    }
}

/// The VPN session the tunnel can rejoin without logging in (written by the tunnel).
enum SavedSessionItem {
    static let account = "session"
    static var exists: Bool { KeychainItem.read(account) != nil }
}

/// When the session from the last login began, for the app's Session section. The tunnel
/// writes it at each login, not on rejoining, since a rejoin is the same session; it
/// goes with the session (see the tunnel's SessionStore). A session saved before this
/// existed has none, so the app shows no Session section for it.
enum SessionClock {
    private static let account = "loginAt"
    /// The server ends a session this long after the login (its Session-Timeout).
    static let limit: TimeInterval = 72 * 3600

    static var loginAt: Date? {
        KeychainItem.read(account).flatMap(TimeInterval.init).map(Date.init(timeIntervalSince1970:))
    }
    static func loggedIn(at date: Date = Date()) { KeychainItem.save(String(date.timeIntervalSince1970), as: account) }
    static func clear() { KeychainItem.delete(account) }

    /// `0:14:07` under a day, so it never reads as a time of day; then `2d 23h 13m`,
    /// leaving out zero parts.
    static func span(_ seconds: TimeInterval) -> String {
        let s = max(0, Int(seconds))
        guard s >= 86_400 else { return String(format: "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60) }
        return [(s / 86_400, "d"), (s % 86_400 / 3600, "h"), (s % 3600 / 60, "m")]
            .filter { $0.0 > 0 }.map { "\($0.0)\($0.1)" }.joined(separator: " ")
    }

    /// For VoiceOver: "2 hours, 14 minutes"; seconds only under a minute.
    static func spoken(_ seconds: TimeInterval) -> String {
        (seconds < 60 ? secondsFormatter : minutesFormatter).string(from: max(0, seconds)) ?? ""
    }
    private static let minutesFormatter = spokenFormatter([.day, .hour, .minute])
    private static let secondsFormatter = spokenFormatter([.second])
    private static func spokenFormatter(_ units: NSCalendar.Unit) -> DateComponentsFormatter {
        let f = DateComponentsFormatter()
        f.unitsStyle = .full
        f.allowedUnits = units
        return f
    }

    enum End: Equatable {
        case at(Date)          // an hour or more away
        case inMinutes(Int)    // 1–59
        case soon              // under a minute, or past the limit
    }

    /// The latest the server ends the session. It can end sooner, after 3 hours with no traffic.
    static func end(loginAt: Date, now: Date) -> End {
        let left = loginAt.addingTimeInterval(limit).timeIntervalSince(now)
        if left >= 3600 { return .at(loginAt.addingTimeInterval(limit)) }
        if left >= 60 { return .inMinutes(Int(left / 60)) }
        return .soon
    }

    /// "Today", "Tomorrow" or the short weekday: the limit is never more than 3 days away.
    static func day(of date: Date, now: Date, calendar: Calendar = .current, locale: Locale = .current) -> String {
        if calendar.isDate(date, inSameDayAs: now) { return "Today" }
        if let tomorrow = calendar.date(byAdding: .day, value: 1, to: now), calendar.isDate(date, inSameDayAs: tomorrow) {
            return "Tomorrow"
        }
        var style = Date.FormatStyle.dateTime.weekday(.abbreviated)
        style.calendar = calendar
        style.timeZone = calendar.timeZone
        style.locale = locale
        return date.formatted(style)
    }
}

/// Generic-password items in the Keychain group the app and its extensions share.
/// Readable after first unlock so auto-connect works with the phone locked.
enum KeychainItem {
    private static let service = "connectanytime"

    private static var accessGroup: String {
        Bundle.main.object(forInfoDictionaryKey: "KeychainGroup") as? String ?? ""
    }

    private static func base(_ account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrAccessGroup as String: accessGroup,
        ]
    }

    static func read(_ account: String) -> String? {
        var q = base(account)
        q[kSecReturnData as String] = true
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }

    /// Replaces the item in place, so a reader in another process never sees it missing
    /// (e.g. the app deciding there's no session to rejoin), and a failed write keeps
    /// the old value rather than losing it.
    @discardableResult
    static func save(_ value: String, as account: String) -> Bool {
        let data = Data(value.utf8)
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let updated = SecItemUpdate(base(account) as CFDictionary, attributes as CFDictionary)
        if updated == errSecSuccess { return true }
        guard updated == errSecItemNotFound else { return false }
        var add = base(account)
        add.merge(attributes) { $1 }
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
    }

    static func delete(_ account: String) {
        SecItemDelete(base(account) as CFDictionary)
    }

    /// Whether the Keychain can't be read yet because the iPhone hasn't been unlocked
    /// since it started (e.g. after an overnight update), as opposed to there being no
    /// such item. Items here are readable from the first unlock on.
    static func isLocked(_ account: String) -> Bool {
        var q = base(account)
        q[kSecReturnAttributes as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: AnyObject?
        return SecItemCopyMatching(q as CFDictionary, &out) == errSecInteractionNotAllowed
    }
}

/// The VPN's recent activity (connects, network changes, reconnects, and why it
/// stopped), written by the tunnel so the app can show why it dropped. In the Keychain
/// like the rest, since there's no shared app group. Holds OpenConnect's status lines
/// and our own, never the password or the session cookie.
enum ActivityLog {
    private static let account = "activity"
    private static let maxLines = 1500 // room for a night of reconnects
    private static let writes = DispatchQueue(label: "connectanytime.activity", qos: .utility)
    /// Lines not yet saved. Only touched on `writes`.
    nonisolated(unsafe) private static var pending: [String] = []

    /// Saved within a second, a burst of lines in one Keychain write.
    static func add(_ line: String) {
        let stamped = "\(Date().formatted(.dateTime.month(.twoDigits).day(.twoDigits).hour(.twoDigits(amPM: .omitted)).minute(.twoDigits).second(.twoDigits))) \(line)"
        writes.async {
            pending.append(stamped)
            if pending.count == 1 { writes.asyncAfter(deadline: .now() + 1) { save() } }
        }
    }

    /// Saves now, e.g. before the tunnel stops.
    static func flush() { writes.sync { save() } }

    private static func save() {
        guard !pending.isEmpty else { return }
        let value = appending(pending, to: KeychainItem.read(account) ?? "")
        pending = []
        KeychainItem.save(value, as: account)
    }

    static func appending(_ entries: [String], to history: String) -> String {
        // Each pending entry counts once, even if its message contains newlines.
        let limit = maxLines - entries.count
        guard limit > 0, !history.isEmpty else { return entries.suffix(maxLines).joined(separator: "\n") }

        var history = history
        return history.withUTF8 { bytes in
            // Keep only the last limit nonempty ranges, even for oversized histories.
            var ranges: [Range<Int>] = []
            ranges.reserveCapacity(limit)
            var oldest = 0
            var hasBlanks = false
            var lastEnd = 0
            forEachLine(in: bytes) { range in
                if !ranges.isEmpty && range.lowerBound > lastEnd + 1 { hasBlanks = true }
                lastEnd = range.upperBound
                if ranges.count < limit {
                    ranges.append(range)
                } else {
                    ranges[oldest] = range
                    oldest = (oldest + 1) % limit
                }
            }

            guard !ranges.isEmpty else { return entries.joined(separator: "\n") }
            var result: String
            if hasBlanks {
                let ordered = ranges[oldest...] + ranges[..<oldest]
                result = ordered.map { String(decoding: bytes[$0], as: UTF8.self) }.joined(separator: "\n")
            } else {
                // Normal logs need just one decode of the retained suffix.
                result = String(decoding: bytes[ranges[oldest].lowerBound..<lastEnd], as: UTF8.self)
            }
            for entry in entries {
                result += "\n"
                result += entry
            }
            return result
        }
    }

    static func read() -> [String] {
        lines(in: KeychainItem.read(account) ?? "")
    }

    static func lines(in history: String) -> [String] {
        var history = history
        return history.withUTF8 { bytes in
            var result: [String] = []
            forEachLine(in: bytes) { result.append(String(decoding: bytes[$0], as: UTF8.self)) }
            return result
        }
    }

    // Match String.split on LF, keeping CRLF intact and skipping empty fields.
    private static func forEachLine(in bytes: UnsafeBufferPointer<UInt8>, _ visit: (Range<Int>) -> Void) {
        var start = 0
        var cursor = 0
        while cursor < bytes.count {
            // Search only the remaining bytes. memchr avoids a Swift loop per byte.
            let newline = bytes[cursor...].withUnsafeBytes { tail -> Int? in
                guard let base = tail.baseAddress, let lf = memchr(base, 10, tail.count) else {
                    return nil
                }
                return cursor + base.distance(to: lf)
            }
            guard let end = newline else { break }
            cursor = end + 1
            if end > start && bytes[end - 1] == 13 { continue }
            if start < end { visit(start..<end) }
            start = cursor
        }
        if start < bytes.count { visit(start..<bytes.count) }
    }

    static func clear() { KeychainItem.delete(account) }
}
