"""Charts for docs/introduction.md (docs/images/intro/*.svg).

Every number is copied from docs/benchmark-*.md; the source is noted next to each data block.
Usage: python3 tools/report/intro_charts.py   (needs matplotlib and a CJK font)
"""
import pathlib

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
from matplotlib import font_manager  # noqa: E402
from matplotlib.patches import Patch  # noqa: E402

OUT = pathlib.Path(__file__).resolve().parents[2] / "docs" / "images" / "intro"
OUT.mkdir(parents=True, exist_ok=True)

# Use whichever CJK font this machine has (Windows: JhengHei, Mac: PingFang, Linux: WenQuanYi / Noto).
names = {f.name for f in font_manager.fontManager.ttflist}
family = next((n for n in ("Microsoft JhengHei", "PingFang TC", "Noto Sans CJK TC", "Noto Sans TC",
                           "WenQuanYi Zen Hei") if n in names), "sans-serif")
plt.rcParams.update({
    "font.family": family, "font.size": 9, "axes.edgecolor": "#c9ccd1", "axes.labelcolor": "#52514e",
    "xtick.color": "#52514e", "ytick.color": "#52514e", "axes.spines.top": False, "axes.spines.right": False,
    "axes.grid": True, "grid.color": "#ebedf0", "grid.linewidth": 0.8, "axes.axisbelow": True,
    "svg.fonttype": "path", "svg.hashsalt": "intro",
})
S = ["#2a78d6", "#eb6834", "#1baf7a"]  # same categorical order as make_charts.py: blue, orange, aqua
INK, MUTED = "#0b0b0b", "#52514e"


def save(fig, name):
    fig.savefig(OUT / f"{name}.svg", bbox_inches="tight", metadata={"Date": None})
    plt.close(fig)


def accent_gap():
    # benchmark-real.md, x-asr-160ms-int8 + VAD 0.65 + CAM++ rows (2026-11-27)
    rows = [("大陸腔朗讀（AISHELL-1）", 4.0, 1), ("台灣腔朗讀（Common Voice zh-TW）", 11.7, 0),
            ("台灣 YouTube 對談與演講", 13.6, 0), ("台大機器學習課程", 13.7, 0),
            ("大陸遠距多人會議（AliMeeting）", 45.5, 1)]
    fig, ax = plt.subplots(figsize=(7.2, 2.6))
    for i, (name, v, k) in enumerate(rows):
        y = len(rows) - 1 - i
        ax.barh(y, v, 0.62, color=S[k])
        ax.text(v + 0.6, y, f"{v:.1f}%", va="center", fontsize=8, color=INK)
    ax.set_yticks(range(len(rows)), [r[0] for r in reversed(rows)], fontsize=8)
    ax.set_xlabel("錯字率 %（越短越好）")
    ax.set_xlim(0, 52)
    ax.grid(axis="y", visible=False)
    ax.legend(handles=[Patch(color=S[0], label="台灣口音"), Patch(color=S[1], label="大陸口音（對照）")],
              frameon=False, loc="upper right", fontsize=8)
    ax.set_title("同一個離線引擎，口音不同錯字率差約 3 倍", loc="left", fontsize=10, color=INK)
    save(fig, "accent-gap")


def taiwan_gains():
    # lower is better: benchmark-real.md (model), benchmark-hotwords.md (vocabulary), benchmark-engines.md (Azure)
    err = [("換成 X-ASR（台灣腔朗讀）", 17.4, 11.7), ("加自訂詞彙（台灣人名地名）", 13.5, 8.2),
           ("改用 Azure zh-TW（台灣腔朗讀）", 11.7, 5.1)]
    # higher is better: benchmark-hotwords.md, benchmark-speakers.md (cvtw)
    acc = [("自訂詞彙認對率", 43, 74), ("說話者正確率（台灣腔兩人，選人數）", 85.1, 96.3)]
    fig, (a1, a2) = plt.subplots(1, 2, figsize=(8.4, 2.5), gridspec_kw={"width_ratios": [1, 1]})
    for ax, rows, xlab, lim in ((a1, err, "錯字率 %（越左越好）", (0, 21)), (a2, acc, "正確率 %（越右越好）", (30, 105))):
        for i, (name, before, after) in enumerate(rows):
            y = len(rows) - 1 - i
            ax.plot([before, after], [y, y], color="#c9ccd1", linewidth=2, zorder=1)
            ax.scatter(before, y, s=60, color="#9aa0a6", edgecolor="white", linewidth=1.5, zorder=3)
            ax.scatter(after, y, s=70, color=S[0], edgecolor="white", linewidth=1.5, zorder=3)
            ax.text(before, y + 0.28, f"{before:g}", ha="center", fontsize=7.5, color=MUTED)
            ax.text(after, y + 0.28, f"{after:g}", ha="center", fontsize=7.5, color=INK)
        ax.set_yticks(range(len(rows)), [r[0] for r in reversed(rows)], fontsize=8)
        ax.set_ylim(-0.6, len(rows) - 0.3)
        ax.set_xlim(*lim)
        ax.set_xlabel(xlab)
        ax.grid(axis="y", visible=False)
    a1.scatter([], [], s=40, color="#9aa0a6", label="改之前")
    a1.scatter([], [], s=40, color=S[0], label="改之後")
    a1.legend(frameon=False, fontsize=8, loc="lower left", bbox_to_anchor=(-0.02, 1.0), ncol=2)
    fig.suptitle("台灣腔的各項改善（實測前後）", x=0.02, ha="left", fontsize=10, color=INK, y=1.0)
    fig.tight_layout(w_pad=3, rect=(0, 0, 1, 0.93))
    save(fig, "taiwan-gains")


def datasets():
    # minutes of audio actually scored: benchmark-real.md, benchmark-noise.md
    rows = [("AliMeeting 多人會議", 80.0, 1), ("YouTube 台灣 CC 影片", 42.2, 0), ("台大機器學習課程", 34.6, 0),
            ("AISHELL-1 朗讀", 17.9, 1), ("Common Voice zh-TW 朗讀", 16.1, 0)]
    fig, ax = plt.subplots(figsize=(7.2, 2.4))
    for i, (name, v, k) in enumerate(rows):
        y = len(rows) - 1 - i
        ax.barh(y, v, 0.62, color=S[k])
        ax.text(v + 1, y, f"{v:g} 分鐘", va="center", fontsize=8, color=INK)
    ax.set_yticks(range(len(rows)), [r[0] for r in reversed(rows)], fontsize=8)
    ax.set_xlim(0, 95)
    ax.set_xlabel("評分用的聲音長度（分鐘）")
    ax.grid(axis="y", visible=False)
    ax.legend(handles=[Patch(color=S[0], label="台灣口音"), Patch(color=S[1], label="大陸口音（對照）")],
              frameon=False, loc="lower right", fontsize=8)
    ax.set_title("真實語音測資：台灣口音約 93 分鐘、對照組約 98 分鐘", loc="left", fontsize=10, color=INK)
    save(fig, "datasets")


if __name__ == "__main__":
    accent_gap()
    taiwan_gains()
    datasets()
    print("wrote", sorted(p.name for p in OUT.glob("*.svg")))
