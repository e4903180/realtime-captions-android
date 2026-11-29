# 延遲紀錄分析

App 的「查看延遲紀錄 → 分享紀錄檔」會產生一個 CSV（ADR-046）。把檔案放到電腦上：

```
python3 tools/latency/latency_report.py 延遲紀錄_2026-11-29_2030.csv
python3 tools/latency/latency_report.py 延遲紀錄.csv --chart latency.png   # 需要 matplotlib
```

輸出每次字幕的統計（每句第一個字的延遲、最慢、依網路分組），以及每一段慢 3 秒以上的時間、卡在手機還是送出後。`--slow 2` 可改門檻，`--tz 8` 是顯示時間的時區。

測試：`python3 -m unittest discover tools/latency`
