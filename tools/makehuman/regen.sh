#!/bin/bash
cd /home/claude/mh/gen
for p in ${PRESETS:-south_asian east_asian southeast_asian african european latina}; do
  python3 gen_human.py ../presets/$p.json ../out/$p.glb > /tmp/gen_$p.log 2>&1
  cd /home/claude/web
  npx gltf-transform resize /home/claude/mh/out/$p.glb /tmp/ra_$p.glb --width 2048 --height 2048 >/dev/null 2>&1 && npx gltf-transform webp /tmp/ra_$p.glb /tmp/rb_$p.glb --quality 85 >/dev/null 2>&1 && npx gltf-transform meshopt /tmp/rb_$p.glb /home/claude/mh/opt/$p.glb >/dev/null 2>&1
  echo "$p done $(stat -c %s /home/claude/mh/opt/$p.glb)" >> /tmp/regen.log
  cd /home/claude/mh/gen
done
echo ALLDONE >> /tmp/regen.log
