#!/usr/bin/env python3
"""生成 Bookself Android 的六款自适应图标与设置页预览图。

两只白底原图（`Bookself_Icon_blue.png` / `Bookself_Icon_brown.png`）沿用旧流程：
前景层把白底按「与白色的差值」转成 alpha，背景层用纯白，合成后与原图逐像素一致。

四张 renders（黑底 / 棕底 / 蓝底）是**满幅不透明底色**，不能套白底流程。这里改成：
  - 前景层 = 整张原图按安全区缩放后贴在透明 108dp 画布中央；
  - 背景层 = 源图边框主色铺满 108dp（只作蒙版外/视差兜底，不重复书本）。
系统蒙版只显示中间 72dp，而原图缩放后仍大于 72dp，所以可见区完全落在原图上，
底色和构图都不被改色；背景层不会在可见区重复出现书本。

自适应图标统一 108dp 画布、72dp 可见、66dp 安全圆；内容包围盒卡进安全圆。
校验见 check() / check_colored() 输出。
"""
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageFilter

ROOT = Path(__file__).resolve().parent.parent
MAKING = ROOT.parent / "bookself making"
BLUE_SRC = Path(sys.argv[1]) if len(sys.argv) > 1 else MAKING / "Bookself_Icon_blue.png"
BROWN_SRC = Path(sys.argv[2]) if len(sys.argv) > 2 else MAKING / "Bookself_Icon_brown.png"
RENDERS = Path(sys.argv[3]) if len(sys.argv) > 3 else MAKING / "renders"
RES = ROOT / "app/src/main/res"
CANVAS_DP = 108
SAFE_DP = 66          # 官方安全区直径
VISIBLE_DP = 72       # 系统蒙版保证可见的中间区域

DENSITIES = {"mdpi": 1.0, "hdpi": 1.5, "xhdpi": 2.0, "xxhdpi": 3.0, "xxxhdpi": 4.0}

EXTRA_ICONS = [
    "01_black_bg_brown",
    "02_black_bg_blue",
    "03_brown_bg_brown",
    "04_blue_bg_blue",
]


def content_bbox(rgb: Image.Image) -> tuple[int, int, int, int]:
    a = np.asarray(rgb).astype(np.int16)
    mask = a.min(axis=2) < 240
    ys, xs = np.where(mask)
    return int(xs.min()), int(ys.min()), int(xs.max()), int(ys.max())


def colored_content_bbox(rgb: Image.Image):
    """满幅底色原图的包围盒：纯色底用「与边框色的差」，渐变底用大半径模糊差。"""
    a = np.asarray(rgb).astype(np.int16)
    border = []
    for i in range(0, 1024, 64):
        border += [rgb.getpixel((i, 0)), rgb.getpixel((i, 1023)),
                   rgb.getpixel((0, i)), rgb.getpixel((1023, i))]
    bg = tuple(int(v) for v in np.median(np.array(border), axis=0))  # type: ignore[assignment]
    border_max = int(np.abs(np.array(border, dtype=np.int16) - np.array(bg)).max())

    if border_max <= 12:
        diff = np.abs(a - np.array(bg)).max(axis=2)
        mask = diff > 10
    else:
        blur = np.asarray(rgb.filter(ImageFilter.GaussianBlur(60))).astype(np.int16)
        mask = np.abs(a - blur).max(axis=2) > 32
    ys, xs = np.where(mask)
    return (int(xs.min()), int(ys.min()), int(xs.max()), int(ys.max())), bg


def scale_for_bbox(bbox, name: str, margin_dp: float = 1.5) -> float:
    w, h = bbox[2] - bbox[0] + 1, bbox[3] - bbox[1] + 1
    half_diag = ((w / 2) ** 2 + (h / 2) ** 2) ** 0.5
    # 留余量，避免重采样 / 包围盒偏心后个别像素越出 66dp 安全圆
    scale_dp = (SAFE_DP / 2 - margin_dp) / half_diag * 1024  # 原图 1024 像素映射成多少 dp
    print(f"{name}: 内容 {w}×{h}px，外接圆半径 {half_diag:.1f}px → 整图缩到 {scale_dp:.1f}dp")
    return scale_dp


def foreground_layer(src_rgb: Image.Image, canvas_px: int, src_scale_dp: float) -> Image.Image:
    """把 source 等比放到 canvas 中央（整图 = src_scale_dp dp），白底转 alpha。"""
    density = canvas_px / CANVAS_DP
    art_px = max(1, int(round(src_scale_dp * density)))
    art = src_rgb.resize((art_px, art_px), Image.LANCZOS)
    canvas = Image.new("RGB", (canvas_px, canvas_px), (255, 255, 255))
    off = (canvas_px - art_px) // 2
    canvas.paste(art, (off, off))

    arr = np.asarray(canvas).astype(np.float32)
    alpha = 1.0 - arr.min(axis=2) / 255.0          # 纯白 → 0，纯黑 → 1
    alpha = np.clip(alpha, 0.0, 1.0)
    rgb = np.zeros_like(arr)
    nz = alpha > 1e-6
    rgb[nz] = (arr[nz] - 255.0 * (1.0 - alpha[nz, None])) / alpha[nz, None]
    rgb = np.clip(rgb, 0, 255)
    out = np.dstack([rgb, alpha[..., None] * 255.0]).astype(np.uint8)
    return Image.fromarray(out, "RGBA")


def colored_layers(src_rgb: Image.Image, canvas_px: int, src_scale_dp: float, bg_color):
    """满幅底色原图：前景 = 原图方块；背景 = 源图边框主色的纯色满幅。

    背景层不能重复书本，否则启动器视差移动前景时会露出第二本书。
    可见圆由前景完整盖住，纯色只服务于蒙版外/视差兜底。
    """
    density = canvas_px / CANVAS_DP
    art_px = max(1, int(round(src_scale_dp * density)))
    art = src_rgb.resize((art_px, art_px), Image.LANCZOS)
    off = (canvas_px - art_px) // 2

    fg = Image.new("RGBA", (canvas_px, canvas_px), (0, 0, 0, 0))
    fg.paste(art, (off, off))

    bg = Image.new("RGB", (canvas_px, canvas_px), tuple(bg_color))
    return fg, bg


def flat_icon(src_rgb: Image.Image, size: int) -> Image.Image:
    return src_rgb.resize((size, size), Image.LANCZOS)


def preview(composite_rgb: Image.Image, scale: float = 3.0) -> Image.Image:
    """模拟启动器：只看 108dp 画布中间 72dp 的可见区域。"""
    side = int(round(VISIBLE_DP * scale))
    canvas = int(round(CANVAS_DP * scale))
    full = composite_rgb.resize((canvas, canvas), Image.LANCZOS)
    off = (canvas - side) // 2
    return full.crop((off, off, off + side, off + side))


def check(name: str, src_rgb: Image.Image, fg: Image.Image, composite: Image.Image, scale_dp: float) -> None:
    canvas = composite.size[0]
    density = canvas / CANVAS_DP
    # 1) 重建误差：前景 + 白底 必须和「缩放后的原图」一致
    art_px = max(1, int(round(scale_dp * density)))
    ref = src_rgb.resize((art_px, art_px), Image.LANCZOS)
    ref_canvas = Image.new("RGB", (canvas, canvas), (255, 255, 255))
    ref_canvas.paste(ref, ((canvas - art_px) // 2, (canvas - art_px) // 2))
    diff = np.abs(np.asarray(composite).astype(np.int16) - np.asarray(ref_canvas).astype(np.int16))
    print(f"{name}: 重建最大误差 {diff.max()} / 平均 {diff.mean():.2f}")

    # 2) 蒙版外残留：圆形蒙版（72dp）之外不能有非白像素
    yy, xx = np.mgrid[0:canvas, 0:canvas]
    r = VISIBLE_DP / 2 * density
    outside = ((xx - canvas / 2) ** 2 + (yy - canvas / 2) ** 2) > r ** 2
    nonwhite = np.asarray(composite).min(axis=2) < 240
    print(f"{name}: 圆蒙版外非白像素 {int((outside & nonwhite).sum())} / {int(nonwhite.sum())}")
    # 3) 安全圆内必须包含全部内容
    r_safe = SAFE_DP / 2 * density
    inside_safe = ((xx - canvas / 2) ** 2 + (yy - canvas / 2) ** 2) <= r_safe ** 2
    print(f"{name}: 安全圆外非白像素 {int((nonwhite & ~inside_safe).sum())}（应为 0）")
    # 4) 前景 alpha 范围
    print(f"{name}: 前景 alpha {fg.getchannel('A').getextrema()}")


def check_colored(name: str, bbox, fg: Image.Image, bg: Image.Image, scale_dp: float) -> None:
    canvas = bg.size[0]
    density = canvas / CANVAS_DP
    art_px = max(1, int(round(scale_dp * density)))
    # 1) 可见区完全落在原图上，且中心与背景层逐像素一致
    center = canvas // 2
    half_visible = VISIBLE_DP / 2 * density
    print(f"{name}: 原图方块 {art_px}px / 可见半径 {half_visible:.1f}px "
          f"（原图半宽 {art_px / 2:.1f}px）")
    if art_px / 2 < half_visible:
        raise SystemExit(f"{name}: 原图没有盖满 72dp 可见区，会露出扩展底色")

    # 2) 内容包围盒必须落在 66dp 安全圆内
    sx = art_px / 1024
    corners = [((x - 512) * sx, (y - 512) * sx) for x in (bbox[0], bbox[2]) for y in (bbox[1], bbox[3])]
    max_r_dp = max((dx * dx + dy * dy) ** 0.5 for dx, dy in corners) / density
    print(f"{name}: 内容包围盒最远角 {max_r_dp:.1f}dp（安全半径 {SAFE_DP / 2:.0f}dp）")
    if max_r_dp > SAFE_DP / 2:
        raise SystemExit(f"{name}: 内容越出 66dp 安全圆")

    # 3) 前景 opaque 方块 + 背景无透明
    print(f"{name}: 前景 alpha {fg.getchannel('A').getextrema()}；背景尺寸 {bg.size}")


def emit(prefix: str, src_rgb: Image.Image, bbox) -> None:
    scale_dp = scale_for_bbox(bbox, prefix)
    for density_name, density in DENSITIES.items():
        canvas = int(round(CANVAS_DP * density))
        fg = foreground_layer(src_rgb, canvas, scale_dp)
        bg = Image.new("RGB", (canvas, canvas), (255, 255, 255))
        composite = bg.copy()
        composite.paste(fg, (0, 0), fg)
        d = RES / f"mipmap-{density_name}"
        d.mkdir(parents=True, exist_ok=True)
        fg.save(d / f"ic_launcher_{prefix}_foreground.png", optimize=True)
        if density_name == "xxxhdpi":
            flat_icon(src_rgb, canvas).save(d / f"ic_launcher_{prefix}.png", optimize=True)
            check(prefix, src_rgb, fg, composite, scale_dp)
            (RES / "drawable-nodpi").mkdir(parents=True, exist_ok=True)
            preview(composite).save(
                RES / f"drawable-nodpi/ic_launcher_preview_{prefix}.png", optimize=True
            )


def emit_colored(prefix: str, src_rgb: Image.Image, bbox, bg_color) -> None:
    # 满幅底图还要照顾包围盒偏心（内容不一定正好居中），多留 1dp 安全余量。
    # 同时原图方块必须盖满 72dp 可见圆，否则蒙版边缘会露出扩展底色。
    scale_dp = max(scale_for_bbox(bbox, prefix, margin_dp=2.5), VISIBLE_DP + 1.0)
    print(f"{prefix}: 采用 {scale_dp:.1f}dp（≥ {VISIBLE_DP + 1.0:.1f}dp 才能盖满可见区）")
    print(f"{prefix}: 边框底色 {bg_color}")
    for density_name, density in DENSITIES.items():
        canvas = int(round(CANVAS_DP * density))
        fg, bg = colored_layers(src_rgb, canvas, scale_dp, bg_color)
        composite = bg.copy()
        composite.paste(fg, (0, 0), fg)
        d = RES / f"mipmap-{density_name}"
        d.mkdir(parents=True, exist_ok=True)
        fg.save(d / f"ic_launcher_{prefix}_foreground.png", optimize=True)
        bg.save(d / f"ic_launcher_{prefix}_background.png", optimize=True)
        if density_name == "xxxhdpi":
            flat_icon(src_rgb, canvas).save(d / f"ic_launcher_{prefix}.png", optimize=True)
            check_colored(prefix, bbox, fg, bg, scale_dp)
            (RES / "drawable-nodpi").mkdir(parents=True, exist_ok=True)
            preview(composite).save(
                RES / f"drawable-nodpi/ic_launcher_preview_{prefix}.png", optimize=True
            )
            write_adaptive_xml(prefix)


def write_adaptive_xml(prefix: str) -> None:
    p = RES / "mipmap-anydpi-v26" / f"ic_launcher_{prefix}.xml"
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        f'    <background android:drawable="@mipmap/ic_launcher_{prefix}_background" />\n'
        f'    <foreground android:drawable="@mipmap/ic_launcher_{prefix}_foreground" />\n'
        '</adaptive-icon>\n',
        encoding="utf-8",
    )


def load(path: Path) -> Image.Image:
    src = Image.open(path)
    if src.size != (1024, 1024):
        raise SystemExit(f"{path}: 期望 1024×1024")
    rgba = src.convert("RGBA")
    if rgba.getchannel("A").getextrema()[0] != 255:
        raise SystemExit(f"{path}: 含半透明像素，需要先做不透明合成")
    return rgba.convert("RGB")


def main() -> None:
    for prefix, path in (("blue", BLUE_SRC), ("brown", BROWN_SRC)):
        rgb = load(path)
        emit(prefix, rgb, content_bbox(rgb))

    for prefix in EXTRA_ICONS:
        rgb = load(RENDERS / f"{prefix}.png")
        bbox, bg = colored_content_bbox(rgb)
        emit_colored(prefix, rgb, bbox, bg)


if __name__ == "__main__":
    main()
