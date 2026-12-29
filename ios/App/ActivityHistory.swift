import Observation

@MainActor @Observable
final class ActivityHistory {
    // nil until the first result. Keep the current snapshot during pull-to-refresh.
    private(set) var lines: [String]?
    private var revision = 0
    private(set) var isClearing = false
    var clearFailed = false

    // A newly opened Activity screen must also wait for the previous one's delete.
    private static var pendingClear: Task<Void, Never>?

    func refresh(read: @MainActor () async -> [String] = {
        await Task.detached(priority: .userInitiated) { ActivityLog.read() }.value
    }) async {
        guard !isClearing, !Task.isCancelled else { return }
        revision += 1
        let request = revision
        if let clear = Self.pendingClear {
            await clear.value
            guard request == revision, !Task.isCancelled else { return }
        }
        let snapshot = await read()
        guard request == revision, !Task.isCancelled else { return }
        lines = snapshot
    }

    func invalidate() {
        revision += 1
    }

    @discardableResult
    func clear(delete: @escaping @Sendable () async -> Bool = { ActivityLog.clear() }) -> Task<Void, Never>? {
        guard Self.pendingClear == nil, lines?.isEmpty == false else { return nil }
        invalidate()
        isClearing = true
        clearFailed = false
        let task = Task.detached(priority: .userInitiated) {
            let success = await delete()
            await self.finishClear(success)
        }
        Self.pendingClear = task
        return task
    }

    private func finishClear(_ success: Bool) {
        if success { lines = [] }
        clearFailed = !success
        isClearing = false
        Self.pendingClear = nil
    }
}
