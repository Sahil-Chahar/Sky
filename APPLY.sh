#!/bin/sh
# Run from the repo root after extracting this zip over it.
rm -f app/src/main/res/drawable/ic_launcher_foreground.xml \
      app/src/main/res/drawable/img_sky_launcher_fg_1794211099435.jpg
echo "Sky update applied. Now: git add -A && git commit -m 'Real llama.cpp, new logo, Siri overlay, security fixes' && git push"
