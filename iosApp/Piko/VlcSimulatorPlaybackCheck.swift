#if DEBUG && targetEnvironment(simulator)
import Foundation
import UIKit

@MainActor
enum VlcSimulatorPlaybackCheck {
    private static var started = false

    static func start(in host: UIView) {
        guard !started else { return }
        started = true
        Task { @MainActor in
            PlayerScreen().checkCompatibilityWhileLoading()
            record("Early compatibility selection passed")
            TelevisionDiscovery(style: .insetGrouped).checkDeviceSelection()
            record("Cast selection and resolution failure feedback passed")
            await exercise(videoOnlyFixture, tracks: false, in: host)
            await exercise(fixture, tracks: true, in: host)
            record("MKV pause/seek/resume probe passed")
        }
    }

    private static func exercise(_ encoded: String, tracks: Bool, in host: UIView) async {
        record(tracks ? "MKV multi-track sample started" : "MKV original video-only sample started")
        let file = FileManager.default.temporaryDirectory
            .appendingPathComponent("piko-vlc-\(UUID().uuidString).mkv")
        guard let mediaBytes = Data(base64Encoded: encoded, options: .ignoreUnknownCharacters) else {
            preconditionFailure("Invalid local MKV fixture")
        }
        do {
            try mediaBytes.write(to: file, options: .atomic)
        } catch {
            preconditionFailure("Could not stage the local MKV fixture: \(error)")
        }

        let screen = PlayerScreen()
        screen.view.frame = host.bounds
        screen.view.isUserInteractionEnabled = false
        host.insertSubview(screen.view, at: 0)
        precondition(screen.startLocalCompatibilityCheck(path: file.path), "Could not open the MKV in PlayerScreen")

        defer {
            screen.close()
            screen.view.removeFromSuperview()
            try? FileManager.default.removeItem(at: file)
        }
        await expect("video output and progress", within: 6, screen: screen) {
            screen.pictureReady && screen.positionMs >= 500 && screen.durationMs >= 11_900 &&
                screen.compatibilityCheckCanSeek
        }
        screen.pinchStarted(x: 120, y: 100)
        screen.pinchChanged(scale: 1.37, x: 124, y: 96)
        screen.pinchEnded(cancelled: false)
        precondition(abs(screen.compatibilityCheckZoom - 1.37) < 0.01, "MKV zoom did not retain the continuous scale")
        screen.pinchStarted(x: 124, y: 96)
        screen.pinchChanged(scale: 1.22, x: 130, y: 93)
        precondition(abs(screen.compatibilityCheckZoom - 1.6714) < 0.01, "MKV zoom did not build on the previous scale")
        screen.pinchEnded(cancelled: true)
        precondition(abs(screen.compatibilityCheckZoom - 1.37) < 0.01, "Cancelled pinch changed the retained scale")
        screen.pinchStarted(x: 124, y: 96)
        screen.pinchChanged(scale: 0.5, x: 124, y: 96)
        screen.pinchEnded(cancelled: false)
        precondition(screen.compatibilityCheckZoom == 1, "Pinching inward should restore the original size")
        record("MKV continuous zoom and cancellation passed")

        screen.doubleTapped(side: 0)
        await expect("pause", within: 2, screen: screen) { screen.compatibilityState == .paused && !screen.playing }
        let target: Int64 = 7_000
        screen.seekEnded(targetMs: target)
        try? await Task.sleep(nanoseconds: 1_000_000_000)
        precondition(!screen.playing && screen.compatibilityState == .paused, "Seeking should keep playback paused")
        precondition(
            abs(screen.compatibilityCheckTimelineMs - target) <= 550,
            "Paused MKV timeline did not retain the target: \(screen.compatibilityCheckTimelineMs) ms"
        )
        record("MKV paused seek target \(target) ms, actual clock \(screen.positionMs) ms before resume")
        await resume(from: target, phase: "resume after paused forward seek", screen: screen)

        screen.doubleTapped(side: 0)
        await expect("pause again", within: 2, screen: screen) { screen.compatibilityState == .paused && !screen.playing }
        let earlier: Int64 = 3_000
        screen.seekEnded(targetMs: earlier)
        await resume(from: earlier, phase: "immediate resume after backward seek", screen: screen)

        if tracks {
            await expect("two embedded audio tracks", within: 2, screen: screen) {
                screen.compatibilityCheckAudioMenuCount == 2 && (screen.compatibilityCheckAudioTrack ?? -1) >= 0
            }
            guard let newTrack = screen.compatibilityCheckSwitchAudio() else {
                preconditionFailure("Could not choose the alternate MKV audio track")
            }
            await expect("select alternate audio track", within: 2, screen: screen) {
                screen.compatibilityCheckAudioTrack == newTrack && screen.playing
            }
            let trackSwitchedAt = screen.positionMs
            await expect("clock advances after selecting audio", within: 2, screen: screen) {
                screen.playing && screen.positionMs >= trackSwitchedAt + 250
            }
            record("MKV embedded audio track selection passed")

            guard let subtitleTrack = screen.compatibilityCheckSelectSubtitle() else {
                preconditionFailure("Could not find the embedded MKV subtitle")
            }
            await expect("select embedded subtitle", within: 2, screen: screen) {
                screen.compatibilityCheckSubtitleTrack == subtitleTrack
            }
            screen.disableCompatibilitySubtitles()
            await expect("turn off embedded subtitle", within: 2, screen: screen) {
                screen.compatibilityCheckSubtitleTrack == -1
            }
            record("MKV embedded subtitle selection passed")
        }
        screen.cancelCompatibility()
        precondition(screen.compatibilityState == .inactive && !screen.playing, "VLC source did not detach")
    }

    private static func resume(from target: Int64, phase: String, screen: PlayerScreen) async {
        screen.doubleTapped(side: 0)
        await expect(phase, within: 4, screen: screen) {
            screen.playing && ((target + 250)...(target + 1_250)).contains(screen.positionMs)
        }
        let resumedAt = screen.positionMs
        await expect("clock advances after \(phase)", within: 2, screen: screen) {
            screen.playing && screen.positionMs >= resumedAt + 250
        }
        record("MKV \(phase) passed at \(screen.positionMs) ms")
    }

    private static func record(_ message: String) {
        FileHandle.standardOutput.write(Data((message + "\n").utf8))
    }

    private static func expect(_ phase: String, within seconds: TimeInterval, screen: PlayerScreen, _ condition: () -> Bool) async {
        let deadline = ProcessInfo.processInfo.systemUptime + seconds
        while !condition() {
            precondition(ProcessInfo.processInfo.systemUptime < deadline,
                         "MKV probe timed out: \(phase), state \(screen.compatibilityState), playing \(screen.playing), position \(screen.positionMs) ms")
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
    }

    // Exact video-only data from the previous RC 2 failure.
    private static let videoOnlyFixture = """
    GkXfo6NChoEBQveBAULygQRC84EIQoKIbWF0cm9za2FCh4EEQoWBAhhTgGcBAAAAAAAOLhFNm3TA
    v4Th8g/eTbuLU6uEFUmpZlOsgaFNu4tTq4QWVK5rU6yBzE27jFOrhBJUw2dTrIIBYU27jFOrhBxT
    u2tTrIINQuwBAAAAAAAAUwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
    AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAFUmpZqa/hOm2+kYq17GD
    D0JATYCETGF2ZldBhExhdmZEiYhAx3AAAAAAABZUrmtAj7+E9fxkea4BAAAAAAAAgNeBAXPFiAAA
    AAAAAAABnIEAIrWcg3VuZIiBAIaPVl9NUEVHNC9JU08vQVZDg4EBI+ODhAX14QDgkLCBYLqBQJqB
    AlWwhFW5gQFV7oEA7AEAAAAAAAACAABjoqUBQsAK/+EAFmdCwAraGJsBEAAAAwAQAAADAUjxImoB
    AARozg/IElTDZ9e/hI9RZANzc85jwItjxYgAAAAAAAAAAWfImUWjh0VOQ09ERVJEh4xMYXZjIGxp
    YngyNjRnyKFFo4hEVVJBVElPTkSHkzAwOjAwOjEyLjAwMDAwMDAwMAAfQ7Z1Rk+/hFkg76zngQCj
    QoOBAACAAAACUgYF//9O3EXpvebZSLeWLNgg2SPu73gyNjQgLSBjb3JlIDE2NSByMzIyMyAwNDgw
    Y2IwIC0gSC4yNjQvTVBFRy00IEFWQyBjb2RlYyAtIENvcHlsZWZ0IDIwMDMtMjAyNSAtIGh0dHA6
    Ly93d3cudmlkZW9sYW4ub3JnL3gyNjQuaHRtbCAtIG9wdGlvbnM6IGNhYmFjPTAgcmVmPTEgZGVi
    bG9jaz0wOjA6MCBhbmFseXNlPTA6MCBtZT1kaWEgc3VibWU9MCBwc3k9MSBwc3lfcmQ9MS4wMDow
    LjAwIG1peGVkX3JlZj0wIG1lX3JhbmdlPTE2IGNocm9tYV9tZT0xIHRyZWxsaXM9MCA4eDhkY3Q9
    MCBjcW09MCBkZWFkem9uZT0yMSwxMSBmYXN0X3Bza2lwPTEgY2hyb21hX3FwX29mZnNldD0wIHRo
    cmVhZHM9MSBsb29rYWhlYWRfdGhyZWFkcz0xIHNsaWNlZF90aHJlYWRzPTAgbnI9MCBkZWNpbWF0
    ZT0xIGludGVybGFjZWQ9MCBibHVyYXlfY29tcGF0PTAgY29uc3RyYWluZWRfaW50cmE9MCBiZnJh
    bWVzPTAgd2VpZ2h0cD0wIGtleWludD0xMCBrZXlpbnRfbWluPTEgc2NlbmVjdXQ9MCBpbnRyYV9y
    ZWZyZXNoPTAgcmM9Y3JmIG1idHJlZT0wIGNyZj0yMy4wIHFjb21wPTAuNjAgcXBtaW49MCBxcG1h
    eD02OSBxcHN0ZXA9NCBpcF9yYXRpbz0xLjQwIGFxPTAAgAAAACVliIQ6EYoAAjFxwABDyjgACAXJ
    ycnJyddddddddddddddddddeo46BAGQAAAAABkGaIBCgzKOOgQDIAAAAAAZBmkARoMyjjoEBLAAA
    AAAGQZpgEaDMo46BAZAAAAAABkGagBGgzKOOgQH0AAAAAAZBmqARoMyjjoECWAAAAAAGQZrAEaDM
    o46BArwAAAAABkGa4BGgzKOOgQMgAAAAAAZBmwARoMyjjoEDhAAAAAAGQZsgEaDMo66BA+iAAAAA
    JmWIggE6EYoAA1fxwABbWjgACHzJycnJyddddddddddddddddddeo46BBEwAAAAABkGaIBCgzKOO
    gQSwAAAAAAZBmkARoMyjjoEFFAAAAAAGQZpgEaDMo46BBXgAAAAABkGagBGgzKOOgQXcAAAAAAZB
    mqARoMyjjoEGQAAAAAAGQZrAEaDMo46BBqQAAAAABkGa4BGgzKOOgQcIAAAAAAZBmwARoMyjjoEH
    bAAAAAAGQZsgEaDMo66BB9CAAAAAJmWIhAToRigADV/HAAFtaOAAIfMnJycnJ111111111111111
    1114o46BCDQAAAAABkGaIBCgzKOOgQiYAAAAAAZBmkARoMyjjoEI/AAAAAAGQZpgEaDMo46BCWAA
    AAAABkGagBGgzKOOgQnEAAAAAAZBmqARoMyjjoEKKAAAAAAGQZrAEaDMo46BCowAAAAABkGa4BGg
    zKOOgQrwAAAAAAZBmwARoMyjjoELVAAAAAAGQZsgEaDMo66BC7iAAAAAJmWIggFKEYoAA4mxwABf
    WjgACJDJycnJyddddddddddddddddddeo46BDBwAAAAABkGaIBCgzKOOgQyAAAAAAAZBmkARoMyj
    joEM5AAAAAAGQZpgEaDMo46BDUgAAAAABkGagBGgzKOOgQ2sAAAAAAZBmqARoMyjjoEOEAAAAAAG
    QZrAEaDMo46BDnQAAAAABkGa4BGgzKOOgQ7YAAAAAAZBmwARoMyjjoEPPAAAAAAGQZsgEaDMo66B
    D6CAAAAAJmWIhAUoRigADibHAAF9aOAAIkMnJycnJ1111111111111111114o46BEAQAAAAABkGa
    IBCgzKOOgRBoAAAAAAZBmkARoMyjjoEQzAAAAAAGQZpgEaDMo46BETAAAAAABkGagBGgzKOOgRGU
    AAAAAAZBmqARoMyjjoER+AAAAAAGQZrAEaDMo46BElwAAAAABkGa4BGgzKOOgRLAAAAAAAZBmwAR
    oMyjjoETJAAAAAAGQZsgEaDMo66BE4iAAAAAJmWIggFKEYoAA4mxwABfWjgACJDJycnJyddddddd
    dddddddddddeH0O2dUPav4QbuwQy54IT7KOOgQAAAAAAAAZBmiAQoMyjjoEAZAAAAAAGQZpAEaDM
    o46BAMgAAAAABkGaYBGgzKOOgQEsAAAAAAZBmoARoMyjjoEBkAAAAAAGQZqgEaDMo46BAfQAAAAA
    BkGawBGgzKOOgQJYAAAAAAZBmuARoMyjjoECvAAAAAAGQZsAEaDMo46BAyAAAAAABkGbIBGgzKOu
    gQOEgAAAACZliIQFKEYoAA4mxwABfWjgACJDJycnJyddddddddddddddddddeKOOgQPoAAAAAAZB
    miAQoMyjjoEETAAAAAAGQZpAEaDMo46BBLAAAAAABkGaYBGgzKOOgQUUAAAAAAZBmoARoMyjjoEF
    eAAAAAAGQZqgEaDMo46BBdwAAAAABkGawBGgzKOOgQZAAAAAAAZBmuARoMyjjoEGpAAAAAAGQZsA
    EaDMo46BBwgAAAAABkGbIBGgzKOugQdsgAAAACZliIIBShGKAAOJscAAX1o4AAiQycnJycnXXXXX
    XXXXXXXXXXXXXqOOgQfQAAAAAAZBmiAQoMyjjoEINAAAAAAGQZpAEaDMo46BCJgAAAAABkGaYBGg
    zKOOgQj8AAAAAAZBmoARoMyjjoEJYAAAAAAGQZqgEaDMo46BCcQAAAAABkGawBGgzKOOgQooAAAA
    AAZBmuARoMyjjoEKjAAAAAAGQZsAEaDMo46BCvAAAAAABkGbIBGgzKOugQtUgAAAACZliIQFKEYo
    AA4mxwABfWjgACJDJycnJyddddddddddddddddddeKOOgQu4AAAAAAZBmiAQoMyjjoEMHAAAAAAG
    QZpAEaDMo46BDIAAAAAABkGaYBGgzKOOgQzkAAAAAAZBmoARoMyjjoENSAAAAAAGQZqgEaDMo46B
    DawAAAAABkGawBGgzKOOgQ4QAAAAAAZBmuARoMyjjoEOdAAAAAAGQZsAEaDMo46BDtgAAAAABkGb
    IBGgzKOugQ88gAAAACZliIIBShGKAAOJscAAX1o4AAiQycnJycnXXXXXXXXXXXXXXXXXXqOOgQ+g
    AAAAAAZBmiAQoMyjjoEQBAAAAAAGQZpAEaDMo46BEGgAAAAABkGaYBGgzKOOgRDMAAAAAAZBmoAR
    oMyjjoERMAAAAAAGQZqgEaDMo46BEZQAAAAABkGawBGgzKOOgRH4AAAAAAZBmuARoMyjjoESXAAA
    AAAGQZsAEaDMo46BEsAAAAAABkGbIBGgzKOugRMkgAAAACZliIQFKEYoAA4mxwABfWjgACJDJycn
    JyddddddddddddddddddeKOOgROIAAAAAAZBmiAQoMwfQ7Z1QUq/hNH+rHzngifYo46BAAAAAAAA
    BkGaQBGgzKOOgQBkAAAAAAZBmmARoMyjjoEAyAAAAAAGQZqAEaDMo46BASwAAAAABkGaoBGgzKOO
    gQGQAAAAAAZBmsARoMyjjoEB9AAAAAAGQZrgEaDMo46BAlgAAAAABkGbABGgzKOOgQK8AAAAAAZB
    myARoMyjroEDIIAAAAAmZYiCAUoRigADibHAAF9aOAAIkMnJycnJ1111111111111111116jjoED
    hAAAAAAGQZogEKDMo46BA+gAAAAABkGaQBGgzKOOgQRMAAAAAAZBmmARoMyjjoEEsAAAAAAGQZqA
    EaDMo46BBRQAAAAABkGaoBGgzKOOgQV4AAAAAAZBmsARoMyjjoEF3AAAAAAGQZrgEaDMo46BBkAA
    AAAABkGbABGgzKOOgQakAAAAAAZBmyARoMwcU7trQOa/hHCdLPC7j7OBALeK94EB8YIBvfCBCbuR
    s4ID6LeL94EB8YIBvfCCAx+7kbOCB9C3i/eBAfGCAb3wggPfu5Gzggu4t4v3gQHxggG98IIEn7uR
    s4IPoLeL94EB8YIBvfCCBV+7kbOCE4i3i/eBAfGCAb3wggYfu5Czghdwt4r3gQHxgggS8IGau5Gz
    ghtYt4v3gQHxgggS8IIBWruRs4IfQLeL94EB8YIIEvCCAhq7kbOCIyi3i/eBAfGCCBLwggLau5Gz
    gicQt4v3gQHxgggS8IIDmruQs4Iq+LeK94EB8YIL8vCBig==
    """

    // FFmpeg 96x64 H.264 test clip with two silent AAC tracks and an SRT subtitle.
    private static let fixture = """
    GkXfo6NChoEBQveBAULygQRC84EIQoKIbWF0cm9za2FCh4EEQoWBAhhTgGcBAAAAAAAYPxFNm3TA
    v4StlItyTbuLU6uEFUmpZlOsgaFNu4tTq4QWVK5rU6yB7027jFOrhBJUw2dTrIICjU27jFOrhBxT
    u2tTrIIXQewBAAAAAAAAUwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
    AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAFUmpZsm/hK0AliMq17GD
    D0JATYCMTGF2ZjYzLjEuMTAyV0GMTGF2ZjYzLjEuMTAyc6SQ66PypzPgHQ3VWnjr3MipBUSJiEDH
    sAAAAAAAFlSua0GYv4TB3pT1rgEAAAAAAACI14EBc8WIhL1lKJomreScgQAitZyDdW5kiIEAho9W
    X01QRUc0L0lTTy9BVkODgQEj44OEBfXhAOCYsIFguoFAmoECVbCMVbmBAVW3gQFVuIECVe6BAOwB
    AAAAAAAAAgAAY6KlAULACv/hABZnQsAK2hibARAAAAMAEAAAAwFI8SJqAQAEaM4PyK4BAAAAAAAA
    WteBAnPFiCO9TKjs//1vnIEAU26HVHJhY2sgQSK1nIN1bmSGhUFfQUFDVqqEB6EgAIOBAiPjg4QH
    oSAA4ZGfgQG1iEC/QAAAAAAAYmSBIFXugQBjooUViFblAK4BAAAAAAAAXdeBA3PFiBD/uEi+++Tf
    nIEAU26HVHJhY2sgQiK1nIN1bmSIgQCGhUFfQUFDVqqEB6EgAIOBAiPjg4QHoSAA4ZGfgQG1iEC/
    QAAAAAAAYmSBIFXugQBjooUViFblAK4BAAAAAAAAL9eBBHPFiA2seEN/SrcGnIEAIrWcg3VuZIiB
    AIaLU19URVhUL1VURjiDgRFV7oEAElTDZ0F4v4RQQv0Sc3OfY8CAZ8iZRaOHRU5DT0RFUkSHjExh
    dmY2My4xLjEwMnNzzmPAi2PFiIS9ZSiaJq3kZ8iZRaOHRU5DT0RFUkSHjExhdmMgbGlieDI2NGfI
    oUWjiERVUkFUSU9ORIeTMDA6MDA6MTIuMDAwMDAwMDAwAHNz0mPAi2PFiCO9TKjs//1vZ8idRaOH
    RU5DT0RFUkSHkExhdmM2My4xLjEwMiBhYWNnyKFFo4hEVVJBVElPTkSHkzAwOjAwOjEyLjEyODAw
    MDAwMABzc9JjwItjxYgQ/7hIvvvk32fInUWjh0VOQ09ERVJEh5BMYXZjNjMuMS4xMDIgYWFjZ8ih
    RaOIRFVSQVRJT05Eh5MwMDowMDoxMi4xMjgwMDAwMDAAc3PSY8CLY8WIDax4Q39KtwZnyJ1Fo4dF
    TkNPREVSRIeQTGF2YzYzLjEuMTAyIHNydGfIoUWjiERVUkFUSU9ORIeTMDA6MDA6MTAuMDAwMDAw
    MDAwAB9DtnVJer+EAhkR4ueBAKOXggAAgNwATGF2YzYzLjEuMTAyAAIwQA6jl4MAAIDcAExhdmM2
    My4xLjEwMgACMEAOo0KDgQAAgAAAAlIGBf//TtxF6b3m2Ui3lizYINkj7u94MjY0IC0gY29yZSAx
    NjUgcjMyMjMgMDQ4MGNiMCAtIEguMjY0L01QRUctNCBBVkMgY29kZWMgLSBDb3B5bGVmdCAyMDAz
    LTIwMjUgLSBodHRwOi8vd3d3LnZpZGVvbGFuLm9yZy94MjY0Lmh0bWwgLSBvcHRpb25zOiBjYWJh
    Yz0wIHJlZj0xIGRlYmxvY2s9MDowOjAgYW5hbHlzZT0wOjAgbWU9ZGlhIHN1Ym1lPTAgcHN5PTEg
    cHN5X3JkPTEuMDA6MC4wMCBtaXhlZF9yZWY9MCBtZV9yYW5nZT0xNiBjaHJvbWFfbWU9MSB0cmVs
    bGlzPTAgOHg4ZGN0PTAgY3FtPTAgZGVhZHpvbmU9MjEsMTEgZmFzdF9wc2tpcD0xIGNocm9tYV9x
    cF9vZmZzZXQ9MCB0aHJlYWRzPTEgbG9va2FoZWFkX3RocmVhZHM9MSBzbGljZWRfdGhyZWFkcz0w
    IG5yPTAgZGVjaW1hdGU9MSBpbnRlcmxhY2VkPTAgYmx1cmF5X2NvbXBhdD0wIGNvbnN0cmFpbmVk
    X2ludHJhPTAgYmZyYW1lcz0wIHdlaWdodHA9MCBrZXlpbnQ9MTAga2V5aW50X21pbj0xIHNjZW5l
    Y3V0PTAgaW50cmFfcmVmcmVzaD0wIHJjPWNyZiBtYnRyZWU9MCBjcmY9MjMuMCBxY29tcD0wLjYw
    IHFwbWluPTAgcXBtYXg9NjkgcXBzdGVwPTQgaXBfcmF0aW89MS40MCBhcT0wAIAAAAAlZYiEOhGK
    AAIxccAAQ8o4AAgFycnJycnXXXXXXXXXXXXXXXXXXqOIggCAgAEYIAejiIMAgIABGCAHo46BAGQA
    AAAABkGaIBCgzKOIggEAgAEYIAejiIMBAIABGCAHo46BAMgAAAAABkGaQBGgzKOIggGAgAEYIAej
    iIMBgIABGCAHo46BASwAAAAABkGaYBGgzKOIggIAgAEYIAejiIMCAIABGCAHo46BAZAAAAAABkGa
    gBGgzKOOgQH0AAAAAAZBmqARoMyjiIICgIABGCAHo4iDAoCAARggB6OOgQJYAAAAAAZBmsARoMyj
    iIIDAIABGCAHo4iDAwCAARggB6OOgQK8AAAAAAZBmuARoMyjiIIDgIABGCAHo4iDA4CAARggB6OO
    gQMgAAAAAAZBmwARoMyjiIIEAIABGCAHo4iDBACAARggB6OOgQOEAAAAAAZBmyARoMyjroED6IAA
    AAAmZYiCAToRigADV/HAAFtaOAAIfMnJycnJ1111111111111111116gm6GVhAPoAFN5bnRoZXRp
    YyBjYXB0aW9um4IjKKOIggSAgAEYIAejiIMEgIABGCAHo46BBEwAAAAABkGaIBCgzKOIggUAgAEY
    IAejiIMFAIABGCAHo46BBLAAAAAABkGaQBGgzKOIggWAgAEYIAejiIMFgIABGCAHo46BBRQAAAAA
    BkGaYBGgzKOOgQV4AAAAAAZBmoARoMyjiIIGAIABGCAHo4iDBgCAARggB6OOgQXcAAAAAAZBmqAR
    oMyjiIIGgIABGCAHo4iDBoCAARggB6OOgQZAAAAAAAZBmsARoMyjiIIHAIABGCAHo4iDBwCAARgg
    B6OOgQakAAAAAAZBmuARoMyjiIIHgIABGCAHo4iDB4CAARggB6OOgQcIAAAAAAZBmwARoMyjjoEH
    bAAAAAAGQZsgEaDMo4iCCACAARggB6OIgwgAgAEYIAejroEH0IAAAAAmZYiEBOhGKAANX8cAAW1o
    4AAh8ycnJycnXXXXXXXXXXXXXXXXXXijiIIIgIABGCAHo4iDCICAARggB6OOgQg0AAAAAAZBmiAQ
    oMyjiIIJAIABGCAHo4iDCQCAARggB6OOgQiYAAAAAAZBmkARoMyjjoEI/AAAAAAGQZpgEaDMo4iC
    CYCAARggB6OIgwmAgAEYIAejjoEJYAAAAAAGQZqAEaDMo4iCCgCAARggB6OIgwoAgAEYIAejjoEJ
    xAAAAAAGQZqgEaDMo4iCCoCAARggB6OIgwqAgAEYIAejjoEKKAAAAAAGQZrAEaDMo4iCCwCAARgg
    B6OIgwsAgAEYIAejjoEKjAAAAAAGQZrgEaDMo46BCvAAAAAABkGbABGgzKOIgguAgAEYIAejiIML
    gIABGCAHo46BC1QAAAAABkGbIBGgzKOIggwAgAEYIAejiIMMAIABGCAHo66BC7iAAAAAJmWIggFK
    EYoAA4mxwABfWjgACJDJycnJyddddddddddddddddddeo4iCDICAARggB6OIgwyAgAEYIAejjoEM
    HAAAAAAGQZogEKDMo46BDIAAAAAABkGaQBGgzKOIgg0AgAEYIAejiIMNAIABGCAHo46BDOQAAAAA
    BkGaYBGgzKOIgg2AgAEYIAejiIMNgIABGCAHo46BDUgAAAAABkGagBGgzKOIgg4AgAEYIAejiIMO
    AIABGCAHo46BDawAAAAABkGaoBGgzKOIgg6AgAEYIAejiIMOgIABGCAHo46BDhAAAAAABkGawBGg
    zKOOgQ50AAAAAAZBmuARoMyjiIIPAIABGCAHo4iDDwCAARggB6OOgQ7YAAAAAAZBmwARoMyjiIIP
    gIABGCAHo4iDD4CAARggB6OOgQ88AAAAAAZBmyARoMyjiIIQAIABGCAHo4iDEACAARggB6OugQ+g
    gAAAACZliIQFKEYoAA4mxwABfWjgACJDJycnJyddddddddddddddddddeKOIghCAgAEYIAejiIMQ
    gIABGCAHo46BEAQAAAAABkGaIBCgzKOOgRBoAAAAAAZBmkARoMyjiIIRAIABGCAHo4iDEQCAARgg
    B6OOgRDMAAAAAAZBmmARoMyjiIIRgIABGCAHo4iDEYCAARggB6OOgREwAAAAAAZBmoARoMyjiIIS
    AIABGCAHo4iDEgCAARggB6OOgRGUAAAAAAZBmqARoMyjjoER+AAAAAAGQZrAEaDMo4iCEoCAARgg
    B6OIgxKAgAEYIAejjoESXAAAAAAGQZrgEaDMo4iCEwCAARggB6OIgxMAgAEYIAejjoESwAAAAAAG
    QZsAEaDMo4iCE4CAARggB6OIgxOAgAEYIAejjoETJAAAAAAGQZsgEaDMH0O2dUcqv4SRk9JY54IU
    AKOIggAAgAEYIAejiIMAAIABGCAHo66B/4iAAAAAJmWIggFKEYoAA4mxwABfWjgACJDJycnJyddd
    dddddddddddddddeo46B/+wAAAAABkGaIBCgzKOIggCAgAEYIAejiIMAgIABGCAHo46BAFAAAAAA
    BkGaQBGgzKOIggEAgAEYIAejiIMBAIABGCAHo46BALQAAAAABkGaYBGgzKOIggGAgAEYIAejiIMB
    gIABGCAHo46BARgAAAAABkGagBGgzKOOgQF8AAAAAAZBmqARoMyjiIICAIABGCAHo4iDAgCAARgg
    B6OOgQHgAAAAAAZBmsARoMyjiIICgIABGCAHo4iDAoCAARggB6OOgQJEAAAAAAZBmuARoMyjiIID
    AIABGCAHo4iDAwCAARggB6OOgQKoAAAAAAZBmwARoMyjiIIDgIABGCAHo4iDA4CAARggB6OOgQMM
    AAAAAAZBmyARoMyjroEDcIAAAAAmZYiEBShGKAAOJscAAX1o4AAiQycnJycnXXXXXXXXXXXXXXXX
    XXijiIIEAIABGCAHo4iDBACAARggB6OOgQPUAAAAAAZBmiAQoMyjiIIEgIABGCAHo4iDBICAARgg
    B6OOgQQ4AAAAAAZBmkARoMyjiIIFAIABGCAHo4iDBQCAARggB6OOgQScAAAAAAZBmmARoMyjjoEF
    AAAAAAAGQZqAEaDMo4iCBYCAARggB6OIgwWAgAEYIAejjoEFZAAAAAAGQZqgEaDMo4iCBgCAARgg
    B6OIgwYAgAEYIAejjoEFyAAAAAAGQZrAEaDMo4iCBoCAARggB6OIgwaAgAEYIAejjoEGLAAAAAAG
    QZrgEaDMo4iCBwCAARggB6OIgwcAgAEYIAejjoEGkAAAAAAGQZsAEaDMo46BBvQAAAAABkGbIBGg
    zKOIggeAgAEYIAejiIMHgIABGCAHo66BB1iAAAAAJmWIggFKEYoAA4mxwABfWjgACJDJycnJyddd
    dddddddddddddddeo4iCCACAARggB6OIgwgAgAEYIAejjoEHvAAAAAAGQZogEKDMo4iCCICAARgg
    B6OIgwiAgAEYIAejjoEIIAAAAAAGQZpAEaDMo4iCCQCAARggB6OIgwkAgAEYIAejjoEIhAAAAAAG
    QZpgEaDMo46BCOgAAAAABkGagBGgzKOIggmAgAEYIAejiIMJgIABGCAHo46BCUwAAAAABkGaoBGg
    zKOIggoAgAEYIAejiIMKAIABGCAHo46BCbAAAAAABkGawBGgzKOIggqAgAEYIAejiIMKgIABGCAH
    o46BChQAAAAABkGa4BGgzKOOgQp4AAAAAAZBmwARoMyjiIILAIABGCAHo4iDCwCAARggB6OOgQrc
    AAAAAAZBmyARoMyjiIILgIABGCAHo4iDC4CAARggB6OugQtAgAAAACZliIQFKEYoAA4mxwABfWjg
    ACJDJycnJyddddddddddddddddddeKOIggwAgAEYIAejiIMMAIABGCAHo46BC6QAAAAABkGaIBCg
    zKOIggyAgAEYIAejiIMMgIABGCAHo46BDAgAAAAABkGaQBGgzKOOgQxsAAAAAAZBmmARoMyjiIIN
    AIABGCAHo4iDDQCAARggB6OOgQzQAAAAAAZBmoARoMyjiIINgIABGCAHo4iDDYCAARggB6OOgQ00
    AAAAAAZBmqARoMyjiIIOAIABGCAHo4iDDgCAARggB6OOgQ2YAAAAAAZBmsARoMyjjoEN/AAAAAAG
    QZrgEaDMo4iCDoCAARggB6OIgw6AgAEYIAejjoEOYAAAAAAGQZsAEaDMo4iCDwCAARggB6OIgw8A
    gAEYIAejjoEOxAAAAAAGQZsgEaDMo4iCD4CAARggB6OIgw+AgAEYIAejroEPKIAAAAAmZYiCAUoR
    igADibHAAF9aOAAIkMnJycnJ1111111111111111116jiIIQAIABGCAHo4iDEACAARggB6OOgQ+M
    AAAAAAZBmiAQoMyjjoEP8AAAAAAGQZpAEaDMo4iCEICAARggB6OIgxCAgAEYIAejjoEQVAAAAAAG
    QZpgEaDMo4iCEQCAARggB6OIgxEAgAEYIAejjoEQuAAAAAAGQZqAEaDMo4iCEYCAARggB6OIgxGA
    gAEYIAejjoERHAAAAAAGQZqgEaDMo46BEYAAAAAABkGawBGgzKOIghIAgAEYIAejiIMSAIABGCAH
    o46BEeQAAAAABkGa4BGgzKOIghKAgAEYIAejiIMSgIABGCAHo46BEkgAAAAABkGbABGgzKOIghMA
    gAEYIAejiIMTAIABGCAHo46BEqwAAAAABkGbIBGgzKOIghOAgAEYIAejiIMTgIABGCAHo66BExCA
    AAAAJmWIhAUoRigADibHAAF9aOAAIkMnJycnJ1111111111111111114o46BE3QAAAAABkGaIBCg
    zB9DtnVCgL+ED+4VpOeCKACjiIIAAIABGCAHo4iDAACAARggB6OOgf/YAAAAAAZBmkARoMyjiIIA
    gIABGCAHo4iDAICAARggB6OOgQA8AAAAAAZBmmARoMyjiIIBAIABGCAHo4iDAQCAARggB6OOgQCg
    AAAAAAZBmoARoMyjiIIBgIABGCAHo4iDAYCAARggB6OOgQEEAAAAAAZBmqARoMyjjoEBaAAAAAAG
    QZrAEaDMo4iCAgCAARggB6OIgwIAgAEYIAejjoEBzAAAAAAGQZrgEaDMo4iCAoCAARggB6OIgwKA
    gAEYIAejjoECMAAAAAAGQZsAEaDMo4iCAwCAARggB6OIgwMAgAEYIAejjoEClAAAAAAGQZsgEaDM
    o66BAviAAAAAJmWIggFKEYoAA4mxwABfWjgACJDJycnJyddddddddddddddddddeo4iCA4CAARgg
    B6OIgwOAgAEYIAejjoEDXAAAAAAGQZogEKDMo4iCBACAARggB6OIgwQAgAEYIAejjoEDwAAAAAAG
    QZpAEaDMo4iCBICAARggB6OIgwSAgAEYIAejjoEEJAAAAAAGQZpgEaDMo4iCBQCAARggB6OIgwUA
    gAEYIAejjoEEiAAAAAAGQZqAEaDMo46BBOwAAAAABkGaoBGgzKOIggWAgAEYIAejiIMFgIABGCAH
    o46BBVAAAAAABkGawBGgzKOIggYAgAEYIAejiIMGAIABGCAHo46BBbQAAAAABkGa4BGgzKOIggaA
    gAEYIAejiIMGgIABGCAHo46BBhgAAAAABkGbABGgzKOOgQZ8AAAAAAZBmyARoMygjaGIggcAAAEY
    IAebgWCgjaGIgwcAAAEYIAebgWAcU7trQPi/hH5ew+a7j7OBALeK94EB8YIEC/CBO7uis4ID6LeL
    94EB8YIEC/CCA/G3j/eBBPGCBAvwggQhsoIjKLuRs4IH0LeL94EB8YIEC/CCBW67kbOCC7i3i/eB
    AfGCBAvwggbOu5Gzgg+gt4v3gQHxggQL8IIILruQs4ITiLeK94EB8YINi/CBHruRs4IXcLeL94EB
    8YINi/CCAWq7kbOCG1i3i/eBAfGCDYvwggLKu5Gzgh9At4v3gQHxgg2L8IIEKruRs4IjKLeL94EB
    8YINi/CCBYq7kbOCJxC3i/eBAfGCDYvwggbqu5Gzgir4t4v3gQHxghS78IIBFg==
    """
}
#endif
