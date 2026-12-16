import CrewKit
import Foundation

/// The WebSocket to Gemini Live, over URLSession. The key goes in a header,
/// not the URL. The server answers in binary frames holding JSON; text
/// frames are taken the same way.
final class GeminiSocket: NSObject, VoiceSocket, URLSessionWebSocketDelegate, @unchecked Sendable {
    private let apiKey: String
    private let lock = NSLock()
    private var session: URLSession?
    private var task: URLSessionWebSocketTask?
    private var onMessage: ((Data) -> Void)?
    private var onClose: ((Int?, String?) -> Void)?
    private var finished = false

    init(apiKey: String) {
        self.apiKey = apiKey
    }

    func open(onMessage: @escaping (Data) -> Void, onClose: @escaping (Int?, String?) -> Void) {
        self.onMessage = onMessage
        self.onClose = onClose
        var request = URLRequest(url: GeminiLive.url)
        request.setValue(apiKey, forHTTPHeaderField: GeminiLive.keyHeader)
        request.timeoutInterval = 20
        let session = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        let task = session.webSocketTask(with: request)
        task.maximumMessageSize = 16 << 20
        self.session = session
        self.task = task
        task.resume()
        receive()
    }

    private func receive() {
        task?.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(.data(let data)):
                self.deliver(data)
                self.receive()
            case .success(.string(let text)):
                self.deliver(Data(text.utf8))
                self.receive()
            case .success:
                self.receive()
            case .failure(let error):
                // The close frame's code and reason say more than the
                // error, and the delegate hears of them just after.
                let task = self.task
                DispatchQueue.global().asyncAfter(deadline: .now() + 0.3) { [weak self] in
                    guard let self else { return }
                    if let task, task.closeCode != .invalid {
                        self.finish(task.closeCode.rawValue, task.closeReason.map { String(decoding: $0, as: UTF8.self) })
                    } else {
                        self.finish(nil, error.localizedDescription)
                    }
                }
            }
        }
    }

    private func deliver(_ data: Data) {
        lock.lock()
        let handler = finished ? nil : onMessage
        lock.unlock()
        handler?(data)
    }

    private func finish(_ code: Int?, _ reason: String?) {
        lock.lock()
        let first = !finished
        finished = true
        let handler = onClose
        lock.unlock()
        guard first else { return }
        session?.invalidateAndCancel()
        handler?(code, reason)
    }

    func send(_ text: String) {
        task?.send(.string(text)) { [weak self] error in
            if let error { self?.finish(nil, error.localizedDescription) }
        }
    }

    func close() {
        lock.lock()
        finished = true
        lock.unlock()
        task?.cancel(with: .normalClosure, reason: nil)
        session?.invalidateAndCancel()
    }

    // MARK: URLSessionWebSocketDelegate

    func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask,
                    didCloseWith closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?) {
        finish(closeCode.rawValue, reason.map { String(decoding: $0, as: UTF8.self) })
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let response = task.response as? HTTPURLResponse, response.statusCode >= 400 {
            let reason = response.statusCode == 401 || response.statusCode == 403
                ? "API key not accepted (HTTP \(response.statusCode))" : "HTTP \(response.statusCode)"
            finish(nil, reason)
        } else if let error {
            finish(nil, error.localizedDescription)
        }
    }
}

/// Fast streaming SSE client for Gemini `streamGenerateContent` (typed mode & stateless TTS).
/// Reuses a single URLSession so HTTP/2 + TLS connections stay warm across turns.
final class GeminiTextClient: VoiceTextClient, @unchecked Sendable {
    private let endpoint: URL
    private let lock = NSLock()
    private var lastWarmUp = Date.distantPast
    private let session: URLSession = {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 25
        config.httpMaximumConnectionsPerHost = 4
        return URLSession(configuration: config)
    }()

    init(url: URL = GeminiLive.textURL) {
        self.endpoint = url
    }

    func warmUp() {
        let now = Date()
        lock.lock()
        let due = now.timeIntervalSince(lastWarmUp) >= 20
        if due { lastWarmUp = now }
        lock.unlock()
        guard due, var comps = URLComponents(url: endpoint, resolvingAgainstBaseURL: false) else { return }
        comps.path = "/"
        comps.query = nil
        guard let hostURL = comps.url else { return }
        var req = URLRequest(url: hostURL)
        req.httpMethod = "HEAD"
        req.timeoutInterval = 10
        session.dataTask(with: req) { _, _, _ in }.resume()
    }

    struct ClientError: LocalizedError {
        let message: String
        var errorDescription: String? { message }
    }

    func stream(apiKey: String, body: JSON,
                onEvent: @escaping (JSON) -> Void,
                onComplete: @escaping (Result<Void, Error>) -> Void) -> () -> Void {
        var request = URLRequest(url: endpoint)
        request.httpMethod = "POST"
        request.setValue(apiKey, forHTTPHeaderField: GeminiLive.keyHeader)
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = Data(body.text.utf8)

        let task = Task {
            do {
                let (bytes, response) = try await session.bytes(for: request)
                if let http = response as? HTTPURLResponse, http.statusCode >= 400 {
                    var bodyData = Data()
                    for try await byte in bytes {
                        bodyData.append(byte)
                        if bodyData.count >= 8192 { break }
                    }
                    if http.statusCode == 401 || http.statusCode == 403 {
                        onComplete(.failure(ClientError(message: "Gemini didn't accept the API key. Check it in Settings.")))
                    } else if let err = try? JSON.parse(bodyData), let msg = err["error"]["message"].string, !msg.isEmpty {
                        onComplete(.failure(ClientError(message: "Gemini request failed: \(msg)")))
                    } else {
                        onComplete(.failure(ClientError(message: "Gemini request failed (HTTP \(http.statusCode)).")))
                    }
                    return
                }
                for try await line in bytes.lines {
                    if Task.isCancelled { return }
                    let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard trimmed.hasPrefix("data:") else { continue }
                    let payload = trimmed.dropFirst(5).trimmingCharacters(in: .whitespaces)
                    guard !payload.isEmpty, payload != "[DONE]" else { continue }
                    if let event = try? JSON.parse(Data(payload.utf8)) {
                        onEvent(event)
                    }
                }
                if !Task.isCancelled {
                    onComplete(.success(()))
                }
            } catch is CancellationError {
                return
            } catch {
                if !Task.isCancelled {
                    onComplete(.failure(ClientError(message: "Gemini request failed: \(error.localizedDescription)")))
                }
            }
        }
        return { task.cancel() }
    }
}
