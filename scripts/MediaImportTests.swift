import Foundation
@main enum MediaImportTests {
    static func main() {
        let link = "https://cdn.example.org/1.jpg?sig=abc%2B123"
        let json = """
        {"schema":"piko.media.v1","title":"../album","items":[{"url":"\(link)","type":"image"},{"url":"\(link)","type":"image"}]}
        """
        let parsed = PikoMediaList(json)
        precondition(parsed?.links.map { $0.absoluteString } == [link])
        precondition(parsed?.skipped == 1 && parsed?.folder == "album")
        precondition(PikoMediaList(json.replacingOccurrences(of:"v1",with:"v3")) == nil)
        for bad in ["file:///abc","http://example.org/a","https://127.0.0.1/a","https://[::1]/a",
                    "https://x.local/a","https://user:pwd@example.org/a","https://example.org/a.m3u8","https://example.org:9000/a"] {
            precondition(PikoMediaList(bad) == nil)
        }
        precondition(PikoMediaList(Array(repeating:link,count:101).joined(separator:"\n")) == nil)
        print("Media import parser passed")
    }
}
