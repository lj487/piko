#if DEBUG && targetEnvironment(simulator)
import Foundation
import UIKit

@MainActor
enum VlcSimulatorPlaybackCheck {
    private static var started = false

    static func start(in host: UIView) {
        guard !started else { return }
        started = true
        let file = FileManager.default.temporaryDirectory
            .appendingPathComponent("piko-vlc-\(UUID().uuidString).mkv")
        guard let mediaBytes = Data(base64Encoded: fixture, options: .ignoreUnknownCharacters) else {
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

        Task { @MainActor in
            defer {
                screen.close()
                screen.view.removeFromSuperview()
                try? FileManager.default.removeItem(at: file)
            }
            await expect("video output and progress", within: 6, screen: screen) {
                screen.pictureReady && screen.positionMs >= 500 && screen.durationMs >= 11_900 &&
                    screen.compatibilityCheckCanSeek
            }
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

            screen.cancelCompatibility()
            precondition(screen.compatibilityState == .inactive && !screen.playing, "VLC source did not detach")
            record("MKV pause/seek/resume probe passed")
        }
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

    // FFmpeg color source, 96x64 at 10 fps for twelve seconds, H.264, no audio.
    private static let fixture = """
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
}
#endif
