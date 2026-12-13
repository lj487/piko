@main
struct PlaybackPolicyTests {
    static func main() {
        for mode in ExitMode.allCases {
            for audio in [true, false] {
                for possible in [true, false] {
                    for fallback in [true, false] {
                        func result(_ playing: Bool, _ locked: Bool) -> ExitMode {
                            PlaybackPolicy.exit(mode: mode, playing: playing, locked: locked,
                                                lockAudio: audio, pipPossible: possible, fallbackAudio: fallback)
                        }
                        precondition(result(false, false) == .pause && result(false, true) == .pause)
                        precondition(result(true, true) == (audio ? .audio : .pause))
                        let expected: ExitMode
                        switch mode {
                        case .ask, .pause: expected = .pause
                        case .pip where possible: expected = .pip
                        case .pip: expected = fallback ? .audio : .pause
                        case .audio: expected = .audio
                        }
                        precondition(result(true, false) == expected)
                    }
                }
            }
        }
        print("128 playback policy combinations passed")
    }
}
