enum ExitMode: String, CaseIterable, Identifiable {
    case pause, audio, pip, ask
    var id: String { rawValue }
    var label: String {
        switch self {
        case .pause: return "暂停"
        case .audio: return "后台音频"
        case .pip: return "自动画中画"
        case .ask: return "每次询问"
        }
    }
}

enum PlaybackPolicy {
    static func exit(mode: ExitMode, playing: Bool, locked: Bool, lockAudio: Bool,
                     pipPossible: Bool, fallbackAudio: Bool) -> ExitMode {
        guard playing else { return .pause }
        if locked { return lockAudio ? .audio : .pause }
        switch mode {
        case .pause, .ask: return .pause
        case .audio: return .audio
        case .pip: return pipPossible ? .pip : (fallbackAudio ? .audio : .pause)
        }
    }
}
