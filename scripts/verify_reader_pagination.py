#!/usr/bin/env python3
"""Bookself 安卓阅读器分页验收（字体 + 页底裁字）。

来源：Hermes skill `bookself-cross-platform` 的 scripts/verify_reader_pagination.py，
加了两件事：
  1. `--font-family` 把 customFont 一起写进 prefs，字体用例（楷体 / 仓耳今楷04）也能验；
  2. 记录 `BookselfPager` 运行时读数（paginatedLines / renderedLines / fits），
     分页 StaticLayout 与 TextView 只要参数不一致就会在这里露出来。

用法：
    python3 scripts/verify_reader_pagination.py --pages 10 --font 32 --line 3.0 --font-family kaiti
退出码：0 全部达标；1 页底裁字/可滚动/页数不足；2 进不去阅读器。
"""
import argparse
import os
import re
import subprocess
import sys
import time

ADB = os.environ.get("ADB", os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"))
PKG = "com.leo.bookself"
PREFS = "/data/data/%s/shared_prefs/bookself.xml" % PKG
SHOT_DIR = os.environ.get("SHOT_DIR", os.path.expanduser("~/.hermes/cache/scratch/verify"))
SCREEN_W, SCREEN_H = 1080, 2400  # Pixel 6 / bookself35


def sh(cmd, timeout=30):
    return subprocess.run([ADB, "shell", cmd], capture_output=True, text=True, timeout=timeout).stdout


def dump():
    sh("uiautomator dump /sdcard/verify_reader.xml")
    return sh("cat /sdcard/verify_reader.xml")


def tap_text(xml, text):
    m = re.findall(r'text="%s"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(text), xml)
    if not m:
        return False
    x1, y1, x2, y2 = map(int, m[0])
    sh("input tap %d %d" % ((x1 + x2) // 2, (y1 + y2) // 2))
    return True


def write_prefs(font, line, font_family):
    """重写 SharedPreferences 注入最坏排版参数。

    必须 push 到 /data/local/tmp 再 run-as cp：
    `run-as sh -c 'cat x > prefs'` 会把文件写成 0 字节（等于清空用户设置），
    `adb shell push` 不是合法命令。
    """
    xml = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <float name="bookself.reader.fontSize" value="%s" />
    <float name="bookself.reader.lineHeight" value="%s" />
    <float name="bookself.reader.charSpacing" value="0.0" />
    <float name="bookself.reader.pageMargin" value="0.02" />
    <int name="bookself.reader.allowJustify" value="1" />
    <string name="bookself.reader.theme">original</string>
    <string name="bookself.reader.customAlignment">left</string>
    <string name="bookself.reader.customFont">%s</string>
</map>
""" % (float(font), float(line), font_family)
    local = "/tmp/bookself_prefs_verify.xml"
    with open(local, "w") as f:
        f.write(xml)
    subprocess.run([ADB, "push", local, "/data/local/tmp/bookself_prefs.xml"],
                   capture_output=True, text=True)
    sh("run-as %s cp /data/local/tmp/bookself_prefs.xml %s" % (PKG, PREFS))
    sh("rm /data/local/tmp/bookself_prefs.xml")
    return "bookself.reader.fontSize" in sh("run-as %s cat %s" % (PKG, PREFS))


def restart_app():
    sh("am force-stop %s" % PKG)
    time.sleep(1)
    sh("am start -n %s/.MainActivity" % PKG)
    time.sleep(5)


def enter_reader():
    xml = dump()
    if not tap_text(xml, "书库"):
        sh("input tap 402 2274")
    time.sleep(2.5)
    xml = dump()
    cells = [tuple(map(int, b)) for b in re.findall(
        r'clickable="true"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)]
    target = None
    for x1, y1, x2, y2 in cells:
        if x2 - x1 > 200 and y2 - y1 > 300 and y1 > 400:
            target = ((x1 + x2) // 2, (y1 + y2) // 2)
            break
    if not target:
        print("!! 书库里找不到可点的书")
        return False
    sh("input tap %d %d" % target)
    time.sleep(2)
    xml = dump()
    for label in ("继续阅读", "开始阅读", "阅读"):
        if tap_text(xml, label):
            time.sleep(6)
            return True
    print("!! 详情页找不到阅读按钮")
    return False


def density():
    out = sh("wm density")
    m = re.search(r"(\d+)\s*dpi", out)
    return int(m.group(1)) / 160.0 if m else 2.625


def text_area(bb, dens):
    """正文文字区（扣掉 52dp 上留白与 64dp 页脚带）。

    TextView 铺满整屏，直接量 view 底边会把页脚进度条当成「末行墨迹」，
    所以必须按版心留白算出真正的文字区底边。
    """
    top = bb[1] + int(round(52 * dens))
    bottom = bb[3] - int(round(64 * dens))
    return top, bottom


def go_to_first_chapter():
    """跳到第 1 章：不跳的话「续读」会落在上次那一页（常常是末页），量不到 10 个不同的页。"""
    xml = dump()
    if not tap_text(xml, "更多"):
        sh("input tap 970 2242")
    time.sleep(1)
    xml = dump()
    if not tap_text(xml, "目录"):
        return False
    time.sleep(1)
    xml = dump()
    if not tap_text(xml, "第1章"):
        # 章节标题不一定是「第1章」，退而点目录里第一行可点项。
        rows = [tuple(map(int, b)) for b in re.findall(
            r'clickable="true"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)]
        rows = [r for r in rows if 400 < r[1] < 1900]
        if not rows:
            return False
        x1, y1, x2, y2 = rows[0]
        sh("input tap %d %d" % ((x1 + x2) // 2, (y1 + y2) // 2))
    time.sleep(1.5)
    return True


def body_bounds(xml):
    boxes = re.findall(
        r'class="android.widget.TextView"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
    best = None
    for b in boxes:
        x1, y1, x2, y2 = map(int, b)
        if y2 - y1 > 1200:
            best = (x1, y1, x2, y2)
    return best


def body_text(xml):
    texts = re.findall(r'text="([^"]*)"', xml)
    return max(texts, key=len) if texts else ""


def last_ink(png, top, bottom, thr=90):
    from PIL import Image
    im = Image.open(png).convert("L")
    w, h = im.size
    px = im.load()
    for y in range(min(bottom, h - 1) - 1, top, -1):
        if sum(1 for x in range(0, w, 4) if px[x, y] < thr) > 3:
            return y
    return None


def pager_readings(tag_lines):
    """从运行时日志里取分页/渲染一致性读数。"""
    bad = [l for l in tag_lines if "fits=false" in l or "sameTypeface=false" in l]
    mismatch = []
    for line in tag_lines:
        m = re.search(r"paginatedLines=(\d+) renderedLines=(\d+)", line)
        if m and m.group(1) != m.group(2):
            mismatch.append(line)
    return bad, mismatch


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pages", type=int, default=10)
    ap.add_argument("--font", default="20")
    ap.add_argument("--line", default="2.0")
    ap.add_argument("--font-family", default="system")
    ap.add_argument("--skip-start-jump", action="store_true")
    ap.add_argument("--no-prefs", action="store_true")
    args = ap.parse_args()

    os.makedirs(SHOT_DIR, exist_ok=True)
    if not args.no_prefs:
        if write_prefs(args.font, args.line, args.font_family):
            print("参数注入: fontSize=%s lineHeight=%s customFont=%s" % (args.font, args.line, args.font_family))
            restart_app()
        else:
            print("!! prefs 注入失败，沿用当前设置")

    sh("setprop log.tag.BookselfPager DEBUG")
    sh("logcat -c")

    if not enter_reader():
        sys.exit(2)

    for _ in range(20):
        if body_bounds(dump()):
            break
        time.sleep(1)
    else:
        print("!! 20 秒内没出现正文容器（排版失败或还在加载），判定失败")
        sys.exit(2)

    before = dump()
    sh("input swipe 540 1700 540 700 500")
    time.sleep(1.5)
    after = dump()
    can_scroll = body_text(before) != body_text(after)
    print("正文可上下滚动(=内容超视口):", can_scroll)
    if can_scroll:
        print("!! 分页塞入的内容超过容器高度，页底必然裁字")
        sys.exit(1)

    if not args.skip_start_jump and not go_to_first_chapter():
        print("!! 跳不到第 1 章，无法从开头量 10 页")
        sys.exit(2)

    results = []
    dens = density()
    for i in range(args.pages):
        xml = dump()
        bb = body_bounds(xml)
        if not bb:
            print("!! 第 %d 页取不到正文容器" % (i + 1))
            break
        t_top, t_bottom = text_area(bb, dens)
        png = os.path.join(SHOT_DIR, "p%02d.png" % i)
        with open(png, "wb") as f:
            subprocess.run([ADB, "exec-out", "screencap", "-p"], stdout=f, timeout=30)
        ink = last_ink(png, t_top, t_bottom)
        margin = t_bottom - ink if ink else None
        results.append(margin)
        print("第 %2d 页: 文字区底=%d 末行墨迹=%s 余量=%s px" % (i + 1, t_bottom, ink, margin))
        sh("input tap %d %d" % (int(SCREEN_W * 0.85), int(SCREEN_H * 0.72)))
        time.sleep(1.2)

    lines = [l for l in sh("logcat -d -s BookselfPager:D").splitlines() if "page=" in l or "paginate" in l]
    bad, mismatch = pager_readings(lines)
    print("\n== 运行时读数 == 记录行数=%d fits=false=%d 行数不一致=%d" % (len(lines), len(bad), len(mismatch)))
    for l in (bad + mismatch)[:5]:
        print("  !", l.strip()[-160:])

    bad_pages = [(i + 1, m) for i, m in enumerate(results) if m is None or m < 8]
    print("\n== 汇总 == 页数=%d 达标(>=8px)=%d 不足=%d" % (len(results), len(results) - len(bad_pages), len(bad_pages)))
    if len(results) < args.pages:
        print("!! 只量到 %d/%d 页，判定失败" % (len(results), args.pages))
        sys.exit(1)
    if bad_pages:
        print("!! 不达标页:", bad_pages)
        sys.exit(1)
    if bad or mismatch:
        print("!! 分页与渲染不一致（字体/参数只改了一边）")
        sys.exit(1)
    print("PASS：所有页最后一行距容器底 >=8px，且 StaticLayout 与 TextView 同参同 Typeface")


if __name__ == "__main__":
    main()
