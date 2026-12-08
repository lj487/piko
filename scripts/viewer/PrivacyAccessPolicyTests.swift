import Foundation

@main
struct PrivacyAccessPolicyTests {
    static func main() {
        func check(_ condition: @autoclosure () -> Bool, _ label: String) {
            precondition(condition(), label)
        }
        var a = PrivacyAccessPolicy(required: true)
        check(a.covered, "cold start is covered")
        a.activate(now: 0, required: true, delay: 15)
        check(a.locked && a.covered, "cold start requires authentication")
        let first = a.epoch
        check(!a.accept(ticket: first, success: false), "cancel must not unlock")
        a.deactivate()
        check(a.accept(ticket: first, success: true), "system dialog may temporarily deactivate")
        check(a.covered, "inactive scene stays covered even after authentication")
        a.activate(now: 1, required: true, delay: 15)
        check(!a.covered, "reveal only on active scene")
        a.deactivate()
        check(a.covered, "app-switcher cover before background")
        a.background(now: 2)
        check(!a.accept(ticket: first, success: true), "stale reply cannot authorize a background session")
        a.activate(now: 16, required: true, delay: 15)
        check(!a.covered, "within grace")
        a.background(now: 20)
        a.background(now: 30)
        a.activate(now: 35, required: true, delay: 15)
        check(a.locked, "repeated background notification must not extend grace")
        check(a.accept(ticket: a.epoch, success: true), "current auth may unlock")
        a.lockNow()
        check(a.locked && a.covered, "manual lock immediately covers")
        let old = a.epoch
        a.background(now: 40)
        a.activate(now: 41, required: true, delay: 300)
        check(a.locked && !a.accept(ticket: old, success: true), "manual lock survives quick return")
        check(a.accept(ticket: a.epoch, success: true), "unlock new session")
        a.background(now: 50)
        a.activate(now: 49, required: true, delay: 300)
        check(a.locked, "clock reversal fails closed")
        check(a.accept(ticket: a.epoch, success: true), "unlock again")
        a.background(now: 60)
        a.activate(now: 60, required: true, delay: 0)
        check(a.locked, "zero grace requires auth on every return")
        a.setRequired(false, authenticated: true)
        check(!a.covered, "authorized setting change disables lock")
        a.deactivate()
        check(a.covered, "privacy preview stays covered even if lock disabled")
        a.activate(now: 61, required: true, delay: 15)
        check(a.locked, "newly enabled policy requires authentication")
        var other = PrivacyAccessPolicy(required: true)
        other.activate(now: 61, required: true, delay: 15)
        check(other.locked, "new scene does not inherit another scene grant")
        print("PrivacyAccessPolicy: all checks passed")
    }
}
