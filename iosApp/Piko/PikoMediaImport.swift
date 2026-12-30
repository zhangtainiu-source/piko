import SwiftUI
import PikoKit
import UniformTypeIdentifiers

// No browser cookies, credentials or redirects. Keep transfers sequential and disk backed.
private final class MediaTransfer: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
    let limit: Int64
    init(limit: Int64) { self.limit = limit; super.init() }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {}
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                    totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        if totalBytesWritten > limit || totalBytesExpectedToWrite > limit { downloadTask.cancel() }
    }
}

struct PikoMediaImport: View {
    @Environment(\.dismiss) private var dismiss
    @State private var list: PikoMediaList?
    @State private var status = ""
    @State private var work: Task<Void, Never>?
    @State private var staging = false
    private var busy: Bool { work != nil }

    var body: some View {
        NavigationView {
            List {
                if let batch = list {
                    Section(header: Text(verbatim: batch.folder)) {
                        Text("有效链接 \(batch.links.count) 条，已过滤或去重 \(batch.skipped) 条")
                        ForEach(Array(Set(batch.links.compactMap { $0.host })).sorted(), id: \.self) { host in
                            Text(verbatim: host)
                        }
                    }
                    Section {
                        Button("在 PikPak 添加链接") {
                            let result = MainViewControllerKt.acceptMediaLinks(text: batch.links.map { $0.absoluteString }.joined(separator: "\n"))
                            if result.isEmpty { dismiss() } else { status = result }
                        }
                        Button("手机中转，按标题上传文件夹") {
                            work = Task { await relay(batch) }
                        }
                    } footer: {
                        Text("云端添加后请确认保存位置。若云端抓取失败，可重新发送失败项并选择中转。中转使用手机流量，每批最多 512 MiB，请保持前台。")
                    }.disabled(busy)
                } else {
                    Text("请从浏览器复制媒体清单或每行一条的 HTTPS 链接，每批最多 100 条。")
                    Button("粘贴并检查") {
                        list = PikoMediaList(UIPasteboard.general.string ?? "")
                        status = list == nil ? "没有可导入的链接。请检查数量、格式和剪贴板权限。" : ""
                    }
                }
                if !status.isEmpty { Text(verbatim: status) }
                if busy && !staging { Button("停止中转", role: .destructive) { work?.cancel() } }
            }
            .navigationTitle("导入网页媒体")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() }.disabled(busy) } }
        }.navigationViewStyle(.stack).interactiveDismissDisabled(busy)
    }

    @MainActor private func relay(_ batch: PikoMediaList) async {
        defer { work = nil; staging = false }
        let owner = MainViewControllerKt.mediaOwner()
        guard !owner.isEmpty else { status = "请先登录 Piko"; return }
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let folder = root.appendingPathComponent(batch.folder, isDirectory: true)
        defer { try? fm.removeItem(at: root) }
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForResource = 300
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }
        var remaining: Int64 = 512 * 1024 * 1024
        do {
            try fm.createDirectory(at: folder, withIntermediateDirectories: true)
            for (index, url) in batch.links.enumerated() {
                try Task.checkCancellation()
                status = "正在中转 \(index+1) / \(batch.links.count)"
                let (local, response) = try await session.download(from: url, delegate: MediaTransfer(limit: remaining))
                defer { try? fm.removeItem(at: local) }
                guard let http = response as? HTTPURLResponse, http.statusCode == 200,
                      let mime = response.mimeType, let type = UTType(mimeType: mime),
                      type.conforms(to: .image) || type.conforms(to: .movie),
                      let ext = type.preferredFilenameExtension,
                      let size = try local.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                      size > 0, Int64(size) <= remaining else { throw URLError(.badServerResponse) }
                remaining -= Int64(size)
                try fm.moveItem(at: local, to: folder.appendingPathComponent(String(format: "%03d.", index+1) + ext))
            }
            try Task.checkCancellation()
            staging = true
            status = "正在准备上传文件夹"
            let message: String = await withCheckedContinuation { continuation in
                MainViewControllerKt.stageMediaFolder(path: folder.path, owner: owner) { result, error in
                    continuation.resume(returning: result ?? "准备上传失败")
                }
            }
            if message.isEmpty { dismiss() } else { status = message }
        } catch {
            status = Task.isCancelled ? "已停止，未提交上传" : "中转失败，未上传本批。请检查直链、文件大小与可用空间，或在浏览器下载。"
        }
    }
}
