# Helpers for driving the emulator only. Never the USB phone.
export PATH=/opt/homebrew/share/android-commandlinetools/platform-tools:$PATH ANDROID_SERIAL=emulator-5584
UI_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd); SHOTS=${SHOTS_OUT:-$UI_DIR/results/shots}; mkdir -p "$SHOTS"; PKG=com.formendurance.headunit
shot(){ adb exec-out screencap -p > $SHOTS/$1.png; }
# tap_text "<exact or prefix text>": finds the view by its text and taps its centre
tap_text(){
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb exec-out cat /sdcard/ui.xml > $UI_DIR/results/ui.xml
  xy=$(python3 - "$1" $UI_DIR/results/ui.xml <<'PY'
import sys,re,html
want=sys.argv[1]; x=open(sys.argv[2],encoding='utf-8',errors='ignore').read()
best=None
for m in re.finditer(r'<node[^>]*?text="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x):
    t=html.unescape(m.group(1))
    if t==want or t.startswith(want):
        a,b,c,d=map(int,m.groups()[1:]); best=((a+c)//2,(b+d)//2)
        if t==want: break
print("%d %d"%best if best else "")
PY
)
  if [ -z "$xy" ]; then echo "NOT FOUND: $1"; return 1; fi
  adb shell input tap $xy; echo "tapped '$1' at $xy"; sleep 1.2
}
texts(){ adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb exec-out cat /sdcard/ui.xml | python3 -c "
import sys,re,html
print(' | '.join(html.unescape(t) for t in re.findall(r'text=\"([^\"]+)\"',sys.stdin.read())))"; }
fix(){ adb emu geo fix $2 $1 20 10 $3 >/dev/null; }   # fix <lat> <lon> <knots>
