# Fastmoor CI — layout checks (APP BUG 8 guard).
# Sourced by run_e2e.sh; uses its helpers (sh_, bc, mark, wait_evt, evt_since, ui_dump, result, shot, key, sget, sput, log).
#
# lay_macros_end  : with ≥12 macros, scroll the Macros list to its end; the LAST card must be whole (same height as the
#                   other identical ci_ov cards), end above the tab bar's top, and open the editor when its name is tapped.
#                   Run at the device's font scale and again at font_scale 1.3 (Samsung-style large text).
# lay_log_end / lay_setup_end : scrolled to the end, the lowest text on the page sits ≥16dp above the tab bar's top.
# Measured values (tab_top, card bounds, heights, gap, swipes) go in the results row; dumps in ui/lay-*.xml, shots lay-*.png.

LAY_N=13

lay_open_tab() { # <macros|log|setup>
  sh_ am start -n "$PKG/.MainActivity" --es tab "$1" >/dev/null
  sleep 1.5
}

lay_swipe() { timeout 15 adb shell input swipe $((SW / 2)) $((SH * 4 / 5)) $((SW / 2)) $((SH / 5)) 350 >/dev/null 2>&1; }

# lay_to_end <tag> <macros|page> [prefix] → LAY_LINE (last measurement), LAY_SWIPES; 0 when the dump stopped changing
lay_to_end() {
  local tag=$1 mode=$2 pre=${3:-} n=0 prev="" cur
  LAY_LINE=""; LAY_SWIPES=0
  while (( n < 30 )); do
    ui_dump "lay-$tag-$n" || return 1
    LAY_LINE=$(python3 "$HERE/layout.py" "$mode" "$UI_XML" $pre 2>&1)
    cur=$(field "$LAY_LINE" sig)
    if [ -n "$prev" ] && [ "$cur" = "$prev" ]; then LAY_SWIPES=$n; return 0; fi
    prev=$cur
    lay_swipe; sleep 0.7; n=$((n + 1))
  done
  LAY_SWIPES=$n; return 1
}

lay_macros_check() { # <check-name> <tag>
  local c=$1 tag=$2 tt lh rh gap xy last opened="no" ok=1 note=""
  lay_open_tab macros
  if ! lay_to_end "$tag" macros ci_ov; then note="list never settled after $LAY_SWIPES swipes; "; ok=0; fi
  shot "lay-$tag-end"
  tt=$(field "$LAY_LINE" tab_top); lh=$(field "$LAY_LINE" last_h); rh=$(field "$LAY_LINE" ref_h)
  gap=$(field "$LAY_LINE" gap); xy=$(field "$LAY_LINE" name_xy); last=$(field "$LAY_LINE" last)
  [[ $last == ci_ov* ]] || { note+="lowest card is '$last', not a ci_ov card; "; }
  if [ -z "$lh" ] || [ -z "$rh" ] || [ -z "$gap" ] || [ "$tt" -lt 0 ] 2>/dev/null; then ok=0; note+="could not measure; "
  else
    (( gap >= 0 )) || { ok=0; note+="last card ends BELOW the tab bar top; "; }
    (( lh >= rh - 2 )) || { ok=0; note+="last card is cut off (height $lh < $rh); "; }
  fi
  if [ -n "$xy" ]; then
    tap "${xy%,*}" "${xy#*,}"; sleep 1.2
    ui_dump "lay-$tag-tap"
    if grep -q 'text="Edit macro"' "$UI_XML"; then opened="yes"; shot "lay-$tag-editor"; key KEYCODE_BACK; sleep 1; else ok=0; note+="tap on the last card's name did not open the editor; "; fi
  else ok=0; note+="last card's name not on screen; "; fi
  local meas="font_scale=$(sget system font_scale) swipes=$LAY_SWIPES tab_top=$tt last=$last card=$(field "$LAY_LINE" card) last_h=$lh ref_h=$rh gap_px=$gap name_tap=$xy editor_opened=$opened"
  if (( ok )); then result "$c" PASS "$meas" "${note}shots/lay-$tag-end.png; dump $(basename "$UI_XML")"
  else result "$c" FAIL "$meas" "${note}shots/lay-$tag-end.png"; fi
}

lay_page_check() { # <check-name> <tab> <tag>
  local c=$1 tab=$2 tag=$3 tt low gap min ok=1 note=""
  lay_open_tab "$tab"
  if ! lay_to_end "$tag" page; then note="page never settled after $LAY_SWIPES swipes; "; ok=0; fi
  shot "lay-$tag-end"
  tt=$(field "$LAY_LINE" tab_top); low=$(field "$LAY_LINE" lowest); gap=$(field "$LAY_LINE" gap)
  min=$(( LAY_DENS * 16 / 160 ))
  if [ -z "$gap" ]; then ok=0; note+="could not measure; "; elif (( gap < min )); then ok=0; note+="lowest text within ${min}px (16dp) of the tab bar: cut off; "; fi
  local meas="font_scale=$(sget system font_scale) swipes=$LAY_SWIPES tab_top=$tt lowest_text_bottom=$low gap_px=$gap min_px=$min lowest_text=$(field "$LAY_LINE" lowest_text)"
  if (( ok )); then result "$c" PASS "$meas" "${note}shots/lay-$tag-end.png"; else result "$c" FAIL "$meas" "${note}shots/lay-$tag-end.png"; fi
}

sec_layout() {
  log "== layout lane (APP BUG 8 guard)"
  local c i mk b64 n fs0
  if [ "$INSTALLED" != 1 ]; then
    for c in lay_import lay_macros_end lay_macros_end_fs130 lay_log_end lay_setup_end; do result "$c" SKIP "" "app not installed"; done
    return 0
  fi
  LAY_DENS=$(sh_ wm density | grep -oE '[0-9]+' | tail -1); [ -z "$LAY_DENS" ] && LAY_DENS=320
  key KEYCODE_WAKEUP; sh_ wm dismiss-keyguard >/dev/null
  mk=$(mark)
  for i in $(seq -w 1 "$LAY_N"); do
    b64=$(printf '{"id":"ci_ov%s","name":"ci_ov%s","enabled":true,"triggers":[],"conds":[],"condMode":"all","steps":[]}' "$i" "$i" | base64 -w0)
    bc IMPORT_MACRO --es b64 "$b64"
  done
  wait_evt "$mk" MACRO_IMPORTED 20000 "" "id=ci_ov$LAY_N" >/dev/null
  n=$(evt_since "$mk" | grep -c ': EVT MACRO_IMPORTED id=ci_ov')
  if (( n >= 12 )); then result lay_import PASS "imported=$n of $LAY_N (density=$LAY_DENS screen=${SW}x${SH})" "IMPORT_MACRO broadcasts, ids ci_ov01..ci_ov$LAY_N"
  else result lay_import FAIL "imported=$n of $LAY_N" "$(evt_brief "$mk" 'MACRO_IMPORT')"; fi
  if (( n >= 12 )); then
    lay_macros_check lay_macros_end fs-default
    fs0=$(sget system font_scale)
    sput system font_scale 1.3; sleep 2
    lay_macros_check lay_macros_end_fs130 fs130
    lay_page_check lay_setup_end_fs130 setup setup-fs130
    if [ -z "$fs0" ]; then sh_ settings delete system font_scale >/dev/null; else sput system font_scale "$fs0"; fi
    sleep 2
  else
    for c in lay_macros_end lay_macros_end_fs130 lay_setup_end_fs130; do result "$c" SKIP "" "fewer than 12 macros imported"; done
  fi
  lay_page_check lay_log_end log log
  lay_page_check lay_setup_end setup setup
  for i in $(seq -w 1 "$LAY_N"); do bc DELETE_MACRO --es id "ci_ov$i"; done
  echo "layout lane: font_scale restored to '$(sget system font_scale)' (was '${fs0:-unset}')" >> "$OUT/dumps/device.txt"
  key HOME; sleep 0.5
}
