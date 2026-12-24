"""Says how much of the middle of a screenshot is coloured: the test video is, a black screen isn't."""
import sys

from PIL import Image

im = Image.open(sys.argv[1]).convert("RGB")
w, h = im.size
part = list(im.crop((0, int(h * 0.36), w, int(h * 0.64))).getdata())
print(100 * sum(max(p) - min(p) > 100 for p in part) // len(part))
