#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""
Make the Palma's Booked-look Jelly with the Go 7's own tool (tools/jelly/style_jelly.py of the shared source), run on
ginkgo's Jelly. The tool's file is not edited; only its input pin is swapped in memory (exactly once), because
ginkgo's Jelly 17 (versionCode 37, the same version) is packaged for another screen density, so its bytes differ.

  python3 -I tools/palma_jelly.py <ginkgo Jelly.apk> <out.apk>
"""
import os, sys

TOOL = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "downloads/shared/tools/jelly/style_jelly.py")
GO7_BASE, GINKGO_BASE = "7bc7b0e14bcf", "0c2367404db7"     # LineageOS 24.0 ginkgo 20261118 product/app/Jelly

src = open(TOOL).read()
anchor = 'BASE_PIN = "%s"' % GO7_BASE
if src.count(anchor) != 1:
    sys.exit("style_jelly.py changed: its BASE_PIN line is not where expected")
src = src.replace(anchor, 'BASE_PIN = "%s"' % GINKGO_BASE)
sys.argv = [TOOL] + sys.argv[1:]
exec(compile(src, TOOL, "exec"), {"__name__": "__main__", "__file__": TOOL})
