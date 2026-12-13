import ActivityKit
import SwiftUI
import WidgetKit

private func waiting(_ context: ActivityViewContext<PikoActivity>) -> Bool {
    if #available(iOS 16.2, *) { return context.isStale && !context.state.finished }
    return false
}

@main
struct PikoLive: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: PikoActivity.self) { context in
            ProbeCard(context: context)
                .padding()
                .widgetURL(context.attributes.link)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.bottom) {
                    ProbeCard(context: context)
                }
            } compactLeading: {
                Image(systemName: "waveform.path.ecg")
            } compactTrailing: {
                if context.state.finished {
                    Image(systemName: "checkmark")
                } else if waiting(context) {
                    Image(systemName: "clock")
                } else {
                    Text("\(context.state.step)/3").monospacedDigit()
                }
            } minimal: {
                Image(systemName: context.state.finished ? "checkmark" : "waveform.path.ecg")
            }
            .widgetURL(context.attributes.link)
            .keylineTint(.cyan)
        }
    }
}

private struct ProbeCard: View {
    let context: ActivityViewContext<PikoActivity>

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            HStack {
                Label("Piko 自签测试", systemImage: "waveform.path.ecg").font(.headline)
                Spacer()
                Text(context.state.label).monospacedDigit()
            }
            ProgressView(value: Double(context.state.step), total: 3)
            HStack {
                Text(waiting(context) ? "等待更新" : "上次更新")
                Text(context.state.updated, style: .time)
                Spacer()
                Text("查看测试详情 ›")
            }
            .font(.caption)
        }
    }
}
