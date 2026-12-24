import re
import sys

want = sys.argv[1]
nodes = re.findall(r"<node [^>]*>", sys.stdin.read())
for matches in (lambda l: l == want, lambda l: l.startswith(want)):
    for node in nodes:
        if any(matches(l) for l in re.findall(r'(?:text|content-desc)="([^"]*)"', node)):
            x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
            print((x1 + x2) // 2, (y1 + y2) // 2)
            sys.exit(0)
sys.exit(1)
