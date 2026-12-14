import Foundation

struct AudioRecordingFile {
  let path: String, name: String, size: Double, duration: Double
}
struct ScreenRecordingFile {
  let path: String, name: String, size: Double, duration: Double
  let enabledMicrophone: Bool
  let audioFile: AudioRecordingFile?, appAudioFile: AudioRecordingFile?
}
struct AVURLAsset { let url: URL, duration = 1.0 }
func CMTimeGetSeconds(_ duration: Double) -> Double { duration }

let fm = FileManager.default
let suite = UUID().uuidString
let defaults = UserDefaults(suiteName: suite)!
let root = fm.temporaryDirectory.appendingPathComponent(suite)
let docsURL = root.appendingPathComponent("shared")
let cachesURL = root.appendingPathComponent("cache")
func enqueue(_ id: String) throws {
  var queue = defaults.array(forKey: "PendingChunks") as? [[String: Any]] ?? []
  queue.append([
    "chunkId": id, "video": id + ".mp4", "hadSeparateAudio": true,
    "micAudio": id + ".m4a", "appAudio": id + "_app.m4a"
  ])
  for suffix in [".mp4", ".m4a", "_app.m4a"] {
    try Data(id.utf8).write(to: docsURL.appendingPathComponent(id + suffix))
  }
  defaults.set(queue, forKey: "PendingChunks")
}

enum Failure: Error { case consumedAnotherTake, missingRecording, wrongOrder }
func checkQueue() throws {
  defer {
    defaults.removePersistentDomain(forName: suite)
    try? fm.removeItem(at: root)
  }

  try fm.createDirectory(at: docsURL, withIntermediateDirectories: true)
  try enqueue("A")
  try enqueue("B")
  let originalFiles = try fm.contentsOfDirectory(atPath: docsURL.path).sorted()
  let originalQueue = NSArray(array: defaults.array(forKey: "PendingChunks")!)
  let missing = try retrieveGlobalRecording(chunkId: "C")
  guard missing == nil,
        originalQueue.isEqual(to: defaults.array(forKey: "PendingChunks") ?? []),
        try fm.contentsOfDirectory(atPath: docsURL.path).sorted() == originalFiles
  else { throw Failure.consumedAnotherTake }

  try enqueue("C")
  guard let recording = try retrieveGlobalRecording(chunkId: "C"),
        recording.name == "C.mp4",
        recording.audioFile?.name == "C.m4a",
        recording.appAudioFile?.name == "C_app.m4a",
        originalQueue.isEqual(to: defaults.array(forKey: "PendingChunks") ?? []),
        try fm.contentsOfDirectory(atPath: docsURL.path).sorted() == originalFiles
  else { throw Failure.missingRecording }

  try enqueue("D")
  let first = try retrieveGlobalRecording(chunkId: "A")
  let newest = try retrieveGlobalRecording(chunkId: nil)
  guard first?.name == "A.mp4", newest?.name == "D.mp4" else { throw Failure.wrongOrder }
}

do {
  try checkQueue()
} catch {
  FileHandle.standardError.write(Data("Recording queue check failed: \(error)\n".utf8))
  exit(1)
}
