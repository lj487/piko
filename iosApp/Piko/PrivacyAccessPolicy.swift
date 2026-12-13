import Foundation

/// Pure lifecycle policy. A successful reply is valid only for the current foreground session.
struct PrivacyAccessPolicy {
    enum Phase { case inactive, active, background }
    private(set) var phase: Phase = .inactive
    private(set) var locked: Bool
    private var required: Bool
    private(set) var epoch: UInt64 = 0
    private var backgroundAt: TimeInterval?

    init(required: Bool) { self.required = required; locked = required }

    var covered: Bool { phase != .active || locked }

    mutating func deactivate() { if phase != .background { phase = .inactive } }

    mutating func background(now: TimeInterval) {
        if phase != .background {
            epoch &+= 1
            backgroundAt = now
        }
        phase = .background
    }

    mutating func activate(now: TimeInterval, required: Bool, delay: TimeInterval) {
        if !required { locked = false }
        else if !self.required { locked = true }
        else if let left = backgroundAt {
            let elapsed = now - left
            if elapsed < 0 || elapsed >= delay { locked = true }
        }
        self.required = required
        backgroundAt = nil
        phase = .active
    }

    mutating func lockNow() {
        locked = true
        epoch &+= 1
    }

    mutating func setRequired(_ required: Bool, authenticated: Bool) {
        epoch &+= 1
        self.required = required
        locked = required && !authenticated
    }

    /// Authentication may briefly deactivate the scene; it must never authorize a later background session.
    mutating func accept(ticket: UInt64, success: Bool) -> Bool {
        guard success, ticket == epoch, phase != .background else { return false }
        locked = false
        return true
    }
}
