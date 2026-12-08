#!/usr/bin/env python3
"""Assert Reader footer geometry on emulator-5554, with controls and rewind visible.

Open a synthetic EPUB, show the toolbar and commit a progress drag before running.
Optional output directory saves the screenshot and accessibility tree used by the test.
"""
import argparse
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path


ADB = Path.home() / 'Library/Android/sdk/platform-tools/adb'
DEVICE = [str(ADB), '-s', 'emulator-5554']


def adb(*args):
    return subprocess.check_output([*DEVICE, *args])


def snapshot():
    path = '/data/local/tmp/bookself-footer.xml'
    adb('shell', 'uiautomator', 'dump', path)
    xml = adb('exec-out', 'cat', path)
    return xml, ET.fromstring(xml)


def bounds(node):
    return tuple(map(int, re.findall(r'\d+', node.get('bounds'))))


def unique(nodes):
    (node,) = nodes
    return node


def button(root, label):
    return bounds(unique([
        node for node in root.iter('node') if node.get('clickable') == 'true'
        and any(child.get('content-desc') == label for child in node.iter('node'))
    ]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    xml, root = snapshot()
    if args.output:
        args.output.mkdir(exist_ok=True, parents=True)
        (args.output / 'footer.xml').write_bytes(xml)
        (args.output / 'footer.png').write_bytes(adb('exec-out', 'screencap', '-p'))

    left = button(root, '回到拖动前的位置')
    right = button(root, '更多')
    bar = bounds(unique([n for n in root.iter('node') if n.get('class') == 'android.widget.ProgressBar']))
    page = bounds(unique([n for n in root.iter('node') if re.fullmatch(r'\d+ / \d+', n.get('text', ''))]))
    body = bounds(unique([n for n in root.iter('node') if n.get('class') == 'androidx.compose.ui.viewinterop.ViewFactoryHolder']))
    print(dict(left=left, progress=bar, right=right, page=page, body=body), flush=True)
    assert left[2] < bar[0] and bar[2] < right[0], 'Progress and button bounds overlap or touch'
    assert left[1:4:2] == right[1:4:2] == bar[1:4:2], 'Button and progress hit areas are not vertically aligned'
    assert left[2] - left[0] == right[2] - right[0] == left[3] - left[1] >= 126, 'Expected symmetric 48 dp buttons'
    assert left[0] - body[0] == body[2] - right[2], 'Button margins are not symmetric'
    assert bar[0] <= page[0] < page[2] <= bar[2] and page[1] >= bar[3], 'Page label leaves its own central slot'
    assert body[3] < bar[1], 'Body view reaches the footer hit areas'
    print(f'Horizontal gaps {bar[0] - left[2]}px and {right[0] - bar[2]}px. Body-to-footer gap {bar[1] - body[3]}px.')


if __name__ == '__main__':
    main()
