import PikoKit
import SwiftUI

struct OnlineSubtitleOptions: View {
    @AppStorage("subtitles.enabled") private var enabled = false
    @AppStorage("subtitles.mode") private var mode = 0
    @AppStorage("subtitles.language") private var language = 0
    @AppStorage("subtitles.noXunlei") private var noXunlei = false
    @AppStorage("subtitles.noCat") private var noCat = false
    @AppStorage("subtitles.machine") private var machine = false
    @AppStorage("subtitles.autoSave") private var autoSave = false
    @AppStorage("subtitles.timeout") private var timeout = 6

    var body: some View {
        Section {
            Toggle("允许在线搜索字幕", isOn: $enabled)
            if enabled {
                Picker("自动搜索与加载", selection: $mode) {
                    Text("仅手动搜索").tag(0)
                    Text("没有字幕时").tag(1)
                    Text("没有中文字幕时").tag(2)
                }.pickerStyle(.menu)
                Picker("中文字幕", selection: $language) {
                    Text("跟随界面").tag(0)
                    Text("简体优先").tag(1)
                    Text("繁体优先").tag(2)
                }.pickerStyle(.menu)
                Toggle("迅雷字幕", isOn: Binding(get: { !noXunlei }, set: { noXunlei = !$0 }))
                Toggle("SubtitleCat", isOn: Binding(get: { !noCat }, set: { noCat = !$0 }))
                Toggle("允许自动加载机器翻译", isOn: $machine)
                Stepper("搜索超时 \(timeout) 秒", value: $timeout, in: 5...15)
                Toggle("自动保存到视频所在网盘目录", isOn: $autoSave)
            }
        } header: {
            Text("在线字幕")
        } footer: {
            Text("搜索会将片名或关键词发给已开启的字幕源。迅雷还会收到可用的视频指纹。自动搜索从下次播放生效。仅完全操作模式可写入网盘，已有文件不会被覆盖。")
        }
    }
}

private final class SubtitleReply: NSObject, IosPlayerReply {
    private var callback: ((Bool) -> Void)?
    init(_ callback: @escaping (Bool) -> Void) { self.callback = callback }
    func done(ok: Bool) {
        callback?(ok)
        callback = nil
    }
}

struct OnlineSubtitleSheet: View {
    let model: any IosOnlineSubtitles
    @Environment(\.dismiss) private var dismiss
    @AppStorage("subtitles.enabled") private var enabled = false
    @State private var text = ""
    @State private var message = ""
    @State private var busy = false
    @State private var source = -1
    @State private var count = 0
    @State private var canSave = false
    @State private var copy = false
    @State private var settings = false
    @State private var initialized = false

    private func refresh() {
        count = Int(model.resultCount)
        message = model.statusText
        canSave = model.canSave
        copy = model.needsCopy
    }

    private func perform(_ action: (SubtitleReply) -> Void) {
        guard !busy else { return }
        busy = true
        action(SubtitleReply { ok in
            busy = false
            refresh()
            if !ok && message.isEmpty { message = "未能完成，请重试" }
        })
    }

    private func search() {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        count = 0
        perform { model.search(terms: text, reply: $0) }
    }

    var body: some View {
        NavigationView {
            Form {
                if enabled && !settings {
                    Section {
                        HStack {
                            TextField("输入片名或编号", text: $text)
                                .disableAutocorrection(true).submitLabel(.search).onSubmit { search() }
                            Button("搜索") { search() }.buttonStyle(.borderless)
                        }
                        Picker("来源", selection: $source) {
                            Text("全部").tag(-1)
                            Text("迅雷字幕").tag(0)
                            Text("SubtitleCat").tag(1)
                        }.pickerStyle(.segmented)
                        if busy { ProgressView() }
                        else if !message.isEmpty { Text(message).font(.footnote).foregroundColor(.secondary) }
                        if canSave {
                            Button(copy ? "另存为副本" : "保存当前字幕到网盘") {
                                perform { model.save(copy: copy, reply: $0) }
                            }
                        }
                    }
                    Section {
                        ForEach(0..<count, id: \.self) { i in
                            if source < 0 || Int(model.resultSource(index: Int32(i))) == source {
                                Button {
                                    perform { model.loadResult(index: Int32(i), reply: $0) }
                                } label: {
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(model.resultTitle(index: Int32(i))).lineLimit(2)
                                        Text(model.resultDetail(index: Int32(i))).font(.caption).foregroundColor(.secondary)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    OnlineSubtitleOptions()
                    Button("清除搜索结果和下载缓存") { model.clearResults(); refresh() }
                }
            }
            .disabled(busy)
            .navigationTitle("在线字幕")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    if enabled { Button(settings ? "返回" : "设置") { settings.toggle() }.disabled(busy) }
                }
                ToolbarItem(placement: .navigationBarTrailing) { Button("完成") { dismiss() } }
            }
            .onAppear {
                guard !initialized else { return }
                initialized = true
                text = model.keyword
                refresh()
                if enabled && count == 0 { search() }
            }
            .onChange(of: enabled) { on in
                if !on { model.clearResults(); refresh() }
                else { settings = true }
            }
        }.navigationViewStyle(.stack)
    }
}
