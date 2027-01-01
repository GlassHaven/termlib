/* repro533: drive vterm into lineinfo[0].continuation==1, then resize.
 *
 * A soft-wrapped line writes continuation=1 on its second row; scrolling
 * shifts lineinfo up, so once the head row scrolls off, ROW 0 carries
 * continuation=1. resize_buffer's chain walk then decrements old_row to -1
 * and the reflow copy reads old_buffer[-old_cols] — heap underflow (#533).
 */
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include "vterm.h"

static int cb_damage(VTermRect r, void *u) { (void)r; (void)u; return 1; }
static int cb_movecursor(VTermPos p, VTermPos o, int v, void *u) { (void)p;(void)o;(void)v;(void)u; return 1; }

int main(void) {
  int rows = 5, cols = 20;
  VTerm *vt = vterm_new(rows, cols);
  vterm_set_utf8(vt, 1);
  VTermScreen *screen = vterm_obtain_screen(vt);
  vterm_screen_enable_reflow(screen, true);
  static VTermScreenCallbacks cbs;
  memset(&cbs, 0, sizeof cbs);
  cbs.damage = cb_damage;
  cbs.movecursor = cb_movecursor;
  vterm_screen_set_callbacks(screen, &cbs, NULL);
  vterm_screen_reset(screen, 1);

  /* One long line that soft-wraps across every row (100 chars over 20 cols
   * = 5 rows), then newlines to scroll its head off the top: row 0 is now a
   * continuation row. */
  char line[101];
  memset(line, 'A', 100); line[100] = 0;
  vterm_input_write(vt, line, strlen(line));
  vterm_input_write(vt, "\r\nx\r\ny\r\n", 8);

  fprintf(stderr, "resizing...\n");
  vterm_set_size(vt, rows, 30);   /* wider: reflow walk runs */
  fprintf(stderr, "survived resize 1\n");
  vterm_set_size(vt, rows, 12);   /* narrower */
  fprintf(stderr, "survived resize 2\n");
  vterm_free(vt);

  /* Excess CSI parameters/subparameters, numeric clamp, fresh REP, and
   * resize-invalidated DECSTBM/DECSLRM scroll regions under ASan. */
  vt = vterm_new(10, 40);
  vterm_set_utf8(vt, 1);
  screen = vterm_obtain_screen(vt);
  vterm_screen_set_callbacks(screen, &cbs, NULL);
  vterm_screen_reset(screen, 1);
  vterm_input_write(vt, "\x1b[9b", 4);
  vterm_input_write(vt, "\x1b[;;;;;;;;;;;;;;;;;;;;;m", 24);
  vterm_input_write(vt, "\x1b[:::::::::::::::::::::m", 24);
  vterm_input_write(vt, "\x1b[999999999999999999999999999999999999;3m", 41);
  vterm_input_write(vt, "\x1b]99999999999999999999999999;ok\x07", 32);
  vterm_input_write(vt, "\x1b[5;9r", 6);
  vterm_set_size(vt, 3, 40);
  vterm_input_write(vt, "\x1b[5S\x1b[5T\x1b[3;1HX\nY", 17);
  vterm_free(vt);

  /* Wide-glyph REP at right margin, invalid UTF-8 lead at buffer boundary,
   * DECRC after shrink, 1-col double-width line with IRM, ESC+NUL/LF in OSC,
   * SGR 38/48 at max CSI args, DECSLRM past right edge, INT_MIN vterm_scroll_rect,
   * off-screen RI rect_clip, and vterm_state_place_image bounds under ASan. */
  vt = vterm_new(24, 80);
  vterm_set_utf8(vt, 1);
  screen = vterm_obtain_screen(vt);
  vterm_screen_set_damage_merge(screen, VTERM_DAMAGE_SCROLL);
  vterm_screen_set_callbacks(screen, &cbs, NULL);
  vterm_screen_reset(screen, 1);
  vterm_input_write(vt, "\x1b[24;78H\xe4\xb8\x80\x1b[b", 14);
  char ubuf[4097];
  memset(ubuf, 'a', sizeof ubuf);
  ubuf[4095] = (char)0xC3;
  ubuf[4096] = 'Z';
  vterm_input_write(vt, ubuf, sizeof ubuf);
  vterm_input_write(vt, "\x1b[24;80H\x1b" "7", 10);
  vterm_set_size(vt, 3, 10);
  vterm_input_write(vt, "\x1b" "8x", 3);
  vterm_set_size(vt, 3, 1);
  vterm_input_write(vt, "\x1b[4h\x1b[3;0s\xef\xb8\x8f\x1b[?69l\x1b[2;9999;2h\x1b#6\x1b[;ra", 38);
  vterm_set_size(vt, 24, 80);
  vterm_input_write(vt, "\x1b]99;abc\x1b\x00\\\x1b]2;title\x1b\n\\ok", 25);
  vterm_input_write(vt, "\x1b[0:0:0:0:0:0:0:0:0:0:0:0:0:0:0:0m\x1b[38m\x1b[48m", 44);
  vterm_input_write(vt, "\x1b[0;0;0;0;0;0;0;0;0;0;0;0;0;0;0;38m\x1b[0;0;0;0;0;0;0;0;0;0;0;0;0;0;0;48m", 70);
  vterm_input_write(vt, "\x1b[?69h\x1b[81s\x1b[?6hx", 17);
  vterm_input_write(vt, "ABCDEFGH\x1b[1;5H\x1b[2147483646X\x1b[5;5H\x1b[2147483646B\x1b[2147483646C", 59);
  for(int i = 0; i < 30; i++)
    vterm_input_write(vt, "\x1b[1;1H\x1bM", 8);
  vterm_input_write(vt, "\x1bP$q\xff\x80m\x1b\\", 9);
  vterm_state_place_image(vterm_obtain_state(vt), 2, 1000000, 1);
  vterm_state_place_image(vterm_obtain_state(vt), -1, 5, 1);
  vterm_free(vt);

  fprintf(stderr, "no crash\n");
  return 0;
}
