import Foundation

struct PikoMediaList {
    struct Manifest: Decodable {
        struct Item: Decodable { let url: String; let type: String }
        let schema: String
        let title: String?
        let items: [Item]
    }
    let links: [URL]
    let folder: String
    let skipped: Int

    static func accepts(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "https", url.user == nil, url.password == nil,
              url.port == nil || url.port == 443, url.fragment == nil,
              let host = url.host?.lowercased(), host.count <= 253, host.contains("."),
              host.range(of: #"^[a-z0-9-]+(\.[a-z0-9-]+)*\.[a-z]{2,63}$"#, options: .regularExpression) != nil,
              !["local","lan","localhost","internal","home","arpa","onion"].contains(String(host.split(separator: ".").last ?? "")),
              !["m3u8","mpd"].contains(url.pathExtension.lowercased()) else { return false }
        return true
    }

    init?(_ text: String) {
        guard text.utf8.count <= 524288 else { return nil }
        let input = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let raw: [String]
        var name = ""
        if input.hasPrefix("{") {
            guard let doc = try? JSONDecoder().decode(Manifest.self, from: Data(input.utf8)),
                  doc.schema == "piko.media.v1", doc.items.allSatisfy({ ["image","video"].contains($0.type) }) else { return nil }
            raw = doc.items.map { $0.url }
            name = doc.title ?? ""
        } else {
            raw = input.split(whereSeparator: { $0.isNewline }).map { String($0) }
        }
        guard raw.count <= 100 else { return nil }
        var seen = Set<String>()
        let valid = raw.compactMap { value -> URL? in
            guard value.utf8.count <= 8192,
                  value.rangeOfCharacter(from: .whitespacesAndNewlines.union(.controlCharacters)) == nil,
                  let u = URL(string: value), Self.accepts(u), seen.insert(u.absoluteString).inserted else { return nil }
            return u
        }
        guard !valid.isEmpty else { return nil }
        links = valid
        skipped = raw.count - valid.count
        let clean = name.components(separatedBy: CharacterSet(charactersIn: "/\\:*?\"<>|").union(.controlCharacters))
            .joined(separator: " ").trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: ".")))
        folder = clean.isEmpty ? "Piko Media" : String(clean.prefix(48))
    }
}
