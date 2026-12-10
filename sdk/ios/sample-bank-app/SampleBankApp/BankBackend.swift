import FacePal
import Foundation

/// The sample bank's back end. A real bank's app sends the enrolment to its own server, which checks
/// the customer's session and passes it to its FacePal connector (`POST /local/v1/enrolments`).
struct BankBackend: EnrolmentForwarder {
    let base: String

    func forward(body: String, idempotencyKey: String) throws -> EnrolmentReceipt {
        guard let url = URL(string: base.trimmingCharacters(in: CharacterSet(charactersIn: "/")) + "/local/v1/enrolments") else {
            throw FacePalProblem(status: 503, code: "BANK_UNAVAILABLE")
        }
        var r = URLRequest(url: url, timeoutInterval: 15)
        r.httpMethod = "POST"
        r.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key")
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = Data(body.utf8)
        let wait = DispatchSemaphore(value: 0)
        var answer: (Int, Data)?
        URLSession.shared.dataTask(with: r) { data, response, _ in
            if let http = response as? HTTPURLResponse { answer = (http.statusCode, data ?? Data()) }
            wait.signal()
        }.resume()
        wait.wait()
        guard let (status, data) = answer else { throw FacePalProblem(status: 503, code: "BANK_UNAVAILABLE") }
        guard status == 200 || status == 201 else {
            let code = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["code"] as? String
            throw FacePalProblem(status: status, code: code ?? "HTTP_\(status)")
        }
        return try EnrolmentReceipt.parse(data)
    }
}
