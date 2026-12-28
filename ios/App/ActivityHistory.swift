import Observation

@MainActor @Observable
final class ActivityHistory {
    // nil until the first result. Keep the current snapshot during pull-to-refresh.
    private(set) var lines: [String]?
    private var revision = 0

    func refresh(read: @MainActor () async -> [String] = {
        await Task.detached(priority: .userInitiated) { ActivityLog.read() }.value
    }) async {
        guard !Task.isCancelled else { return }
        revision += 1
        let request = revision
        let snapshot = await read()
        guard request == revision, !Task.isCancelled else { return }
        lines = snapshot
    }

    func invalidate() {
        revision += 1
    }

    func clear() {
        invalidate()
        lines = []
    }
}
