import Foundation
import PhotosUI
import UIKit
import UniformTypeIdentifiers
import PikoKit

/// iOS 原生系统相册选择器（基于 `PHPickerViewController`，支持 iOS 15+ 免授权隐私多选照片与视频）。
/// 在 `PikoApp.swift` 启动时注册到 `IosPhotoPickerBridge`。
final class IosNativePhotoPicker: NSObject, IosNativePhotoPickerDelegate {
    private var activeSession: PhotoPickSession?

    func presentPhotoPicker(host: UIViewController, completion: IosPhotoPickCompletion) {
        DispatchQueue.main.async { [weak self, weak host] in
            guard let self, let host else { return }
            var configuration = PHPickerConfiguration()
            configuration.selectionLimit = 0
            configuration.preferredAssetRepresentationMode = .current
            configuration.selection = .ordered

            let picker = PHPickerViewController(configuration: configuration)
            let session = PhotoPickSession(completion: completion) { [weak self] finished in
                if self?.activeSession === finished {
                    self?.activeSession = nil
                }
            }
            self.activeSession = session
            picker.delegate = session
            picker.presentationController?.delegate = session
            host.present(picker, animated: true, completion: nil)
        }
    }
}

private final class PhotoPickSession: NSObject, PHPickerViewControllerDelegate, UIAdaptivePresentationControllerDelegate {
    private let completion: IosPhotoPickCompletion
    private let onRelease: (PhotoPickSession) -> Void
    private var finished = false

    init(completion: IosPhotoPickCompletion, onRelease: @escaping (PhotoPickSession) -> Void) {
        self.completion = completion
        self.onRelease = onRelease
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        guard !finished else { return }
        finished = true
        onRelease(self)
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        guard !finished else { return }
        finished = true
        picker.dismiss(animated: true)

        guard !results.isEmpty else {
            onRelease(self)
            return
        }

        let tempBase = FileManager.default.temporaryDirectory
            .appendingPathComponent("piko-photo-pick", isDirectory: true)
            .appendingPathComponent(UUID().uuidString, isDirectory: true)

        let lock = NSLock()
        let group = DispatchGroup()
        var pathsByIndex: [Int: String] = [:]
        var failedCount = 0

        for (index, result) in results.enumerated() {
            let provider = result.itemProvider
            let typeId = Self.preferredTypeIdentifier(for: provider)
            group.enter()
            provider.loadFileRepresentation(forTypeIdentifier: typeId) { sourceUrl, _ in
                defer { group.leave() }
                guard let sourceUrl else {
                    lock.lock()
                    failedCount += 1
                    lock.unlock()
                    return
                }
                let itemDir = tempBase.appendingPathComponent("\(index)", isDirectory: true)
                do {
                    try FileManager.default.createDirectory(at: itemDir, withIntermediateDirectories: true)
                    let fileName = Self.resolvedFileName(
                        suggestedName: provider.suggestedName,
                        sourceUrl: sourceUrl,
                        typeIdentifier: typeId,
                    )
                    let destUrl = itemDir.appendingPathComponent(fileName)
                    if FileManager.default.fileExists(atPath: destUrl.path) {
                        try FileManager.default.removeItem(at: destUrl)
                    }
                    try FileManager.default.copyItem(at: sourceUrl, to: destUrl)
                    lock.lock()
                    pathsByIndex[index] = destUrl.path
                    lock.unlock()
                } catch {
                    try? FileManager.default.removeItem(at: itemDir)
                    lock.lock()
                    failedCount += 1
                    lock.unlock()
                }
            }
        }

        group.notify(queue: .main) { [completion, onRelease] in
            let orderedPaths = (0..<results.count).compactMap { pathsByIndex[$0] }
            onRelease(self)
            completion.onCompleted(filePaths: orderedPaths, failedCount: Int32(failedCount))
        }
    }

    private static func preferredTypeIdentifier(for provider: NSItemProvider) -> String {
        if provider.hasItemConformingToTypeIdentifier(UTType.movie.identifier),
           !provider.hasItemConformingToTypeIdentifier(UTType.livePhoto.identifier) {
            return UTType.movie.identifier
        }
        if provider.hasItemConformingToTypeIdentifier(UTType.image.identifier) {
            return UTType.image.identifier
        }
        return UTType.item.identifier
    }

    private static let knownMediaExtensions: Set<String> = [
        "jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "bmp", "tiff", "tif", "dng", "raw", "avif",
        "mp4", "mov", "m4v", "mkv", "avi", "wmv", "webm", "3gp", "3g2", "ts", "mts", "m2ts", "flv",
        "mp3", "m4a", "aac", "wav", "flac",
    ]

    private static func resolvedFileName(suggestedName: String?, sourceUrl: URL, typeIdentifier: String) -> String {
        let sourceExt = sourceUrl.pathExtension.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedExt = !sourceExt.isEmpty
            ? sourceExt
            : (UTType(typeIdentifier)?.preferredFilenameExtension ?? "")

        let rawFallback = sourceUrl.lastPathComponent.isEmpty ? "media" : sourceUrl.lastPathComponent
        let fallbackExt = (rawFallback as NSString).pathExtension.lowercased()
        let fallback = (!fallbackExt.isEmpty || resolvedExt.isEmpty)
            ? rawFallback
            : "\(rawFallback).\(resolvedExt)"

        let sanitizedSuggested = suggestedName?
            .replacingOccurrences(of: "/", with: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard let base = sanitizedSuggested, !base.isEmpty else {
            return fallback
        }
        let baseExt = (base as NSString).pathExtension.lowercased()
        if !baseExt.isEmpty && Self.knownMediaExtensions.contains(baseExt) {
            return base
        }
        if !resolvedExt.isEmpty {
            return "\(base).\(resolvedExt)"
        }
        return fallback
    }
}
