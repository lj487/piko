# 车屏小画面的第三方来源

`iosApp/Piko/CarPlayback.swift` 里“把画面一帧帧当‘正在播放’的封面”和“跳过系统半秒等待”的办法来自
[Burak4Arslan/video-on-carplay](https://github.com/burak4arslan/video-on-carplay)（MIT）。停车锁、字幕、按键和投屏是另写的。
停车锁“拿不准就不放”的思路参考了 [developer2013/dashmirror](https://github.com/developer2013/dashmirror)（MIT），没有用它的代码。

```
MIT License

Copyright (c) 2026 Burak4Arslan

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
