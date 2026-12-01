import Foundation
import PikoKit
import UIKit

/// 手机闲不闲：海报、大头照这些不急的活，只在充电、不烫、没开省电模式时做。
final class PowerState: NSObject, IosPowerDelegate {
    private let lock = NSLock()
    private var charging = false

    override init() {
        super.init()
        let device = UIDevice.current
        device.isBatteryMonitoringEnabled = true
        refresh()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(refresh),
            name: UIDevice.batteryStateDidChangeNotification,
            object: nil
        )
    }

    @objc private func refresh() {
        let state = UIDevice.current.batteryState
        lock.lock()
        charging = state == .charging || state == .full
        lock.unlock()
    }

    func isResting() -> Bool {
        lock.lock()
        let plugged = charging
        lock.unlock()
        let info = ProcessInfo.processInfo
        return plugged && !info.isLowPowerModeEnabled && info.thermalState == .nominal
    }
}
