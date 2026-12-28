import Foundation

/// Split routes sent by the server, before making the tunnel settings.
enum SplitRoute {
    /// "10.0.0.0/255.0.0.0" or "10.0.0.0/8" → the address and its dotted mask. IPv6 entries are skipped.
    static func ipv4(_ route: String) -> (address: String, mask: String)? {
        var input = route
        return input.withUTF8 { bytes in
            // Only ASCII guarantees that the delimiters are standalone characters.
            guard bytes.allSatisfy({ $0 < 128 }) else { return splitCharacters(route) }
            let separator = UInt8(ascii: "/")
            guard let slash = bytes.firstIndex(of: separator) else { return nil }
            let address = bytes[..<slash]
            let suffix = bytes[(slash + 1)...]
            // String.split omits empty parts, including leading and repeated slashes.
            guard !address.isEmpty, !suffix.contains(separator) else { return splitCharacters(route) }
            guard !address.contains(UInt8(ascii: ":")) else { return nil }
            let ip = String(decoding: address, as: UTF8.self)
            let mask = String(decoding: suffix, as: UTF8.self)
            return resolve(ip, mask, dotted: suffix.contains(UInt8(ascii: ".")))
        }
    }

    private static func splitCharacters(_ route: String) -> (address: String, mask: String)? {
        let parts = route.split(separator: "/").map(String.init)
        guard parts.count == 2, !parts[0].contains(":") else { return nil }
        return resolve(parts[0], parts[1], dotted: parts[1].contains("."))
    }

    private static func resolve(_ address: String, _ mask: String, dotted: Bool) -> (address: String, mask: String)? {
        if dotted { return (address, mask) }
        guard let bits = Int(mask), (0...32).contains(bits) else { return nil }
        return (address, masks[bits])
    }

    private static let masks = (0...32).map { bits in
        let mask = bits == 0 ? 0 : UInt32.max << (32 - bits)
        return "\(mask >> 24).\((mask >> 16) & 255).\((mask >> 8) & 255).\(mask & 255)"
    }
}
