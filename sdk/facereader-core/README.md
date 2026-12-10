# sdk/facereader-core (red zone: ML lead and security lead)

The on-phone face check (design 4.6, component 03). Stage R builds the C++ core and its models.
Until then:

- `api/kotlin`: the `FaceReader` interface the Android SDK calls (Kotlin, no Android types).
- `api/swift`: the same interface for the iOS SDK (Swift package `FaceReaderAPI`).
- `mock/kotlin`, `mock/swift`: `MockFaceReader`, scripted outcomes, no camera, no model.

Results carry scores and context only (`contracts/liveness-evidence.schema.json`). Nothing in the
interface can carry an image, a frame, an embedding or a template, and nothing may be added that
could (CLAUDE.md, "Never").
