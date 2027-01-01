#include "vterm_internal.h"

#include <stdio.h>
#include <string.h>

#include "rect.h"
#include "utf8.h"

#define UNICODE_SPACE 0x20
#define UNICODE_LINEFEED 0x0a

#undef DEBUG_REFLOW

/* State of the pen at some moment in time, also used in a cell */
typedef struct
{
  /* After the bitfield */
  VTermColor   fg, bg;

  unsigned int bold      : 1;
  unsigned int underline : 2;
  unsigned int italic    : 1;
  unsigned int blink     : 1;
  unsigned int reverse   : 1;
  unsigned int conceal   : 1;
  unsigned int strike    : 1;
  unsigned int font      : 4; /* 0 to 9 */
  unsigned int small     : 1;
  unsigned int baseline  : 2;

  /* Extra state storage that isn't strictly pen-related */
  unsigned int protected_cell : 1;
  unsigned int dwl            : 1; /* on a DECDWL or DECDHL line */
  unsigned int dhl            : 2; /* on a DECDHL line (1=top 2=bottom) */
} ScreenPen;

/* Internal representation of a screen cell */
typedef struct
{
  uint32_t chars[VTERM_MAX_CHARS_PER_CELL];
  ScreenPen pen;
} ScreenCell;

struct VTermScreen
{
  VTerm *vt;
  VTermState *state;

  const VTermScreenCallbacks *callbacks;
  void *cbdata;

  VTermDamageSize damage_merge;
  /* start_row == -1 => no damage */
  VTermRect damaged;
  VTermRect pending_scrollrect;
  int pending_scroll_downward, pending_scroll_rightward;

  int rows;
  int cols;

  unsigned int global_reverse : 1;
  unsigned int reflow : 1;

  /* Primary and Altscreen. buffers[1] is lazily allocated as needed */
  ScreenCell *buffers[2];

  /* buffer will == buffers[0] or buffers[1], depending on altscreen */
  ScreenCell *buffer;

  /* buffer for a single screen row used in scrollback storage callbacks */
  VTermScreenCell *sb_buffer;

  ScreenPen pen;
};

static inline void clearcell(const VTermScreen *screen, ScreenCell *cell)
{
  cell->chars[0] = 0;
  cell->pen = screen->pen;
}

static inline ScreenCell *getcell(const VTermScreen *screen, int row, int col)
{
  if(row < 0 || row >= screen->rows)
    return NULL;
  if(col < 0 || col >= screen->cols)
    return NULL;
  return screen->buffer + (screen->cols * row) + col;
}

static ScreenCell *alloc_buffer(VTermScreen *screen, int rows, int cols)
{
  ScreenCell *new_buffer = vterm_allocator_malloc(screen->vt, sizeof(ScreenCell) * rows * cols);

  for(int row = 0; row < rows; row++) {
    for(int col = 0; col < cols; col++) {
      clearcell(screen, &new_buffer[row * cols + col]);
    }
  }

  return new_buffer;
}

static void damagerect(VTermScreen *screen, VTermRect rect)
{
  VTermRect emit;

  switch(screen->damage_merge) {
  case VTERM_DAMAGE_CELL:
    /* Always emit damage event */
    emit = rect;
    break;

  case VTERM_DAMAGE_ROW:
    /* Emit damage longer than one row. Try to merge with existing damage in
     * the same row */
    if(rect.end_row > rect.start_row + 1) {
      // Bigger than 1 line - flush existing, emit this
      vterm_screen_flush_damage(screen);
      emit = rect;
    }
    else if(screen->damaged.start_row == -1) {
      // None stored yet
      screen->damaged = rect;
      return;
    }
    else if(rect.start_row == screen->damaged.start_row) {
      // Merge with the stored line
      if(screen->damaged.start_col > rect.start_col)
        screen->damaged.start_col = rect.start_col;
      if(screen->damaged.end_col < rect.end_col)
        screen->damaged.end_col = rect.end_col;
      return;
    }
    else {
      // Emit the currently stored line, store a new one
      emit = screen->damaged;
      screen->damaged = rect;
    }
    break;

  case VTERM_DAMAGE_SCREEN:
  case VTERM_DAMAGE_SCROLL:
    /* Never emit damage event */
    if(screen->damaged.start_row == -1)
      screen->damaged = rect;
    else {
      rect_expand(&screen->damaged, &rect);
    }
    return;

  default:
    DEBUG_LOG("TODO: Maybe merge damage for level %d\n", screen->damage_merge);
    return;
  }

  if(screen->callbacks && screen->callbacks->damage)
    (*screen->callbacks->damage)(emit, screen->cbdata);
}

static void damagescreen(VTermScreen *screen)
{
  VTermRect rect = {
    .start_row = 0,
    .end_row   = screen->rows,
    .start_col = 0,
    .end_col   = screen->cols,
  };

  damagerect(screen, rect);
}

static int putglyph(VTermGlyphInfo *info, VTermPos pos, void *user)
{
  VTermScreen *screen = user;
  ScreenCell *cell = getcell(screen, pos.row, pos.col);

  if(!cell)
    return 0;

  int width = info->width;
  if(width < 1)
    return 0;
  if(width > screen->cols - pos.col)
    width = screen->cols - pos.col;

  int damage_start_col = pos.col;
  int end_col = pos.col + width;
  if(end_col > screen->cols)
    end_col = screen->cols;
  int damage_end_col = end_col;

  /* Overwriting the right half of a wide glyph splits it; blank the left half. */
  if(pos.col > 0 && cell->chars[0] == (uint32_t)-1) {
    ScreenCell *left = getcell(screen, pos.row, pos.col - 1);
    if(left)
      left->chars[0] = 0;
    damage_start_col = pos.col - 1;
  }

  int i;
  for(i = 0; i < VTERM_MAX_CHARS_PER_CELL && info->chars[i]; i++) {
    cell->chars[i] = info->chars[i];
    cell->pen = screen->pen;
  }
  if(i < VTERM_MAX_CHARS_PER_CELL)
    cell->chars[i] = 0;
  if(info->chars[0] == 0x10eeee) {
    cell->pen.fg = screen->state->pen.fg;
    const VTermColor *color = &screen->state->pen.underline_color;
    cell->chars[4] = 0;
    cell->chars[14] = VTERM_COLOR_IS_INDEXED(color) ? color->indexed.idx :
      (color->rgb.red << 16) | (color->rgb.green << 8) | color->rgb.blue;
  }

  for(int col = 1; col < width && (pos.col + col) < screen->cols; col++)
    getcell(screen, pos.row, pos.col + col)->chars[0] = (uint32_t)-1;

  /* Overwriting the left half of a wide glyph leaves an orphaned continuation
   * marker in end_col; blank it so get_cell does not treat the new width-1
   * glyph as double-width. */
  if(end_col < screen->cols) {
    ScreenCell *right = getcell(screen, pos.row, end_col);
    if(right && right->chars[0] == (uint32_t)-1) {
      right->chars[0] = 0;
      damage_end_col = end_col + 1;
    }
  }

  VTermRect rect = {
    .start_row = pos.row,
    .end_row   = pos.row+1,
    .start_col = damage_start_col,
    .end_col   = damage_end_col,
  };

  cell->pen.protected_cell = info->protected_cell;
  cell->pen.dwl            = info->dwl;
  cell->pen.dhl            = info->dhl;

  if(screen->callbacks && screen->callbacks->edit)
    screen->callbacks->edit(rect, screen->cbdata);

  damagerect(screen, rect);

  return 1;
}

static void sb_pushline_from_row(VTermScreen *screen, int row, bool soft_wrapped, int scroll_end_row)
{
  VTermPos pos = { .row = row };
  for(pos.col = 0; pos.col < screen->cols; pos.col++)
    vterm_screen_get_cell(screen, pos, screen->sb_buffer + pos.col);

  if(screen->callbacks->sb_pushline_sr)
    (screen->callbacks->sb_pushline_sr)(screen->cols, screen->sb_buffer, soft_wrapped, scroll_end_row, screen->cbdata);
  else
    (screen->callbacks->sb_pushline)(screen->cols, screen->sb_buffer, screen->cbdata);
}

static int moverect_internal(VTermRect dest, VTermRect src, void *user)
{
  VTermScreen *screen = user;

  int cols = src.end_col - src.start_col;
  int downward = src.start_row - dest.start_row;

  if(cols <= 0 || src.end_row <= src.start_row ||
     dest.start_row < 0 || dest.end_row > screen->rows ||
     dest.start_col < 0 || dest.end_col > screen->cols ||
     src.start_row < 0 || src.end_row > screen->rows ||
     src.start_col < 0 || src.end_col > screen->cols)
    return 0;

  if(screen->callbacks && (screen->callbacks->sb_pushline_sr || screen->callbacks->sb_pushline) &&
     dest.start_row == 0 && dest.start_col == 0 &&        // starts top-left corner
     dest.end_col == screen->cols &&                      // full width
     screen->buffer == screen->buffers[BUFIDX_PRIMARY]) { // not altscreen
    for(int row = 0; row < src.start_row; row++) {
      bool soft_wrapped = (screen->state && screen->state->pushed_softwrap &&
                           row < screen->state->pushed_softwrap_count)
        ? (screen->state->pushed_softwrap[row] != 0)
        : false;
      sb_pushline_from_row(screen, row, soft_wrapped, src.end_row);
    }
  }

  int init_row, test_row, inc_row;
  if(downward < 0) {
    init_row = dest.end_row - 1;
    test_row = dest.start_row - 1;
    inc_row  = -1;
  }
  else {
    init_row = dest.start_row;
    test_row = dest.end_row;
    inc_row  = +1;
  }

  for(int row = init_row; row != test_row; row += inc_row) {
    if(src.start_col > 0 || src.end_col < screen->cols ||
       dest.start_col > 0 || dest.end_col < screen->cols) {
      if(src.start_col > 0 && getcell(screen, row + downward, src.start_col)->chars[0] == (uint32_t)-1) {
        getcell(screen, row + downward, src.start_col - 1)->chars[0] = 0;
        getcell(screen, row + downward, src.start_col)->chars[0] = 0;
        VTermRect extra = { row + downward, row + downward + 1, src.start_col - 1, src.start_col };
        damagerect(screen, extra);
      }
      if(src.end_col < screen->cols && getcell(screen, row + downward, src.end_col)->chars[0] == (uint32_t)-1) {
        getcell(screen, row + downward, src.end_col - 1)->chars[0] = 0;
        getcell(screen, row + downward, src.end_col)->chars[0] = 0;
        VTermRect extra = { row + downward, row + downward + 1, src.end_col, src.end_col + 1 };
        damagerect(screen, extra);
      }
      if(dest.start_col > 0 && getcell(screen, row, dest.start_col)->chars[0] == (uint32_t)-1) {
        getcell(screen, row, dest.start_col - 1)->chars[0] = 0;
        VTermRect extra = { row, row + 1, dest.start_col - 1, dest.start_col };
        damagerect(screen, extra);
      }
      if(dest.end_col < screen->cols && getcell(screen, row, dest.end_col)->chars[0] == (uint32_t)-1) {
        getcell(screen, row, dest.end_col)->chars[0] = 0;
        VTermRect extra = { row, row + 1, dest.end_col, dest.end_col + 1 };
        damagerect(screen, extra);
      }
    }
    memmove(getcell(screen, row, dest.start_col),
            getcell(screen, row + downward, src.start_col),
            cols * sizeof(ScreenCell));
  }

  return 1;
}

static int moverect_user(VTermRect dest, VTermRect src, void *user)
{
  VTermScreen *screen = user;

  if(screen->callbacks && screen->callbacks->moverect) {
    if(screen->damage_merge != VTERM_DAMAGE_SCROLL)
      // Avoid an infinite loop
      vterm_screen_flush_damage(screen);

    if((*screen->callbacks->moverect)(dest, src, screen->cbdata))
      return 1;
  }

  damagerect(screen, dest);

  return 1;
}

static int erase_internal(VTermRect rect, int selective, void *user)
{
  VTermScreen *screen = user;

  if(rect.start_row < 0)
    rect.start_row = 0;
  if(rect.end_row > screen->rows)
    rect.end_row = screen->rows;
  if(rect.start_col < 0)
    rect.start_col = 0;
  if(rect.end_col > screen->cols)
    rect.end_col = screen->cols;
  if(rect.start_row >= rect.end_row || rect.start_col >= rect.end_col)
    return 1;

  for(int row = rect.start_row; row < screen->state->rows && row < rect.end_row; row++) {
    const VTermLineInfo *info = vterm_state_get_lineinfo(screen->state, row);

    if(!selective) {
      if(rect.start_col > 0 && rect.start_col < screen->cols &&
         getcell(screen, row, rect.start_col)->chars[0] == (uint32_t)-1) {
        getcell(screen, row, rect.start_col - 1)->chars[0] = 0;
        VTermRect extra = { row, row + 1, rect.start_col - 1, rect.start_col };
        damagerect(screen, extra);
      }
      if(rect.end_col > rect.start_col && rect.end_col < screen->cols &&
         getcell(screen, row, rect.end_col)->chars[0] == (uint32_t)-1) {
        getcell(screen, row, rect.end_col)->chars[0] = 0;
        VTermRect extra = { row, row + 1, rect.end_col, rect.end_col + 1 };
        damagerect(screen, extra);
      }
    }

    /* Inline images (#583): a full non-selective row erase invalidates every
     * image slice whose cells it overwrites; report it with one edit rect. */
    if(!selective && screen->callbacks && screen->callbacks->edit) {
      VTermRect changed = { row, row + 1, rect.start_col, rect.end_col };
      screen->callbacks->edit(changed, screen->cbdata);
    }

    for(int col = rect.start_col; col < rect.end_col; col++) {
      ScreenCell *cell = getcell(screen, row, col);
      if(!cell)
        continue;

      if(selective && cell->pen.protected_cell)
        continue;

      if(selective && screen->callbacks && screen->callbacks->edit) {
        VTermRect changed = { row, row + 1, col, col + 1 };
        screen->callbacks->edit(changed, screen->cbdata);
      }

      cell->chars[0] = 0;
      cell->pen = (ScreenPen){
        /* Only copy .fg and .bg; leave things like rv in reset state */
        .fg = screen->pen.fg,
        .bg = screen->pen.bg,
      };
      cell->pen.dwl = info->doublewidth;
      cell->pen.dhl = info->doubleheight;
    }
  }

  return 1;
}

static int erase_user(VTermRect rect, int selective, void *user)
{
  VTermScreen *screen = user;

  damagerect(screen, rect);

  return 1;
}

static int erase(VTermRect rect, int selective, void *user)
{
  /* Inline images (#583): a full non-selective screen erase drops them all. */
  VTermScreen *screen = user;
  if(!selective && rect.start_row == 0 && rect.start_col == 0 &&
      rect.end_row == screen->rows && rect.end_col == screen->cols &&
      screen->callbacks && screen->callbacks->clear_images)
    screen->callbacks->clear_images(screen->cbdata);
  erase_internal(rect, selective, user);
  return erase_user(rect, 0, user);
}

static int scrollrect(VTermRect rect, int downward, int rightward, void *user)
{
  VTermScreen *screen = user;

  int height = rect.end_row - rect.start_row;
  int width  = rect.end_col - rect.start_col;
  if(height <= 0 || width <= 0)
    return 1;

  if(downward > height)
    downward = height;
  else if(downward < -height)
    downward = -height;

  if(rightward > width)
    rightward = width;
  else if(rightward < -width)
    rightward = -width;

  /* Inline images (#583): they anchor to cells, so they move with the scroll. */
  if(screen->callbacks && screen->callbacks->scroll)
    screen->callbacks->scroll(rect, downward, rightward, screen->cbdata);

  if(screen->damage_merge != VTERM_DAMAGE_SCROLL) {
    vterm_scroll_rect(rect, downward, rightward,
        moverect_internal, erase_internal, screen);

    vterm_screen_flush_damage(screen);

    vterm_scroll_rect(rect, downward, rightward,
        moverect_user, erase_user, screen);

    return 1;
  }

  if(screen->damaged.start_row != -1 &&
     !rect_intersects(&rect, &screen->damaged)) {
    vterm_screen_flush_damage(screen);
  }

  if(screen->pending_scrollrect.start_row == -1) {
    screen->pending_scrollrect = rect;
    screen->pending_scroll_downward  = downward;
    screen->pending_scroll_rightward = rightward;
  }
  else if(rect_equal(&screen->pending_scrollrect, &rect) &&
     ((screen->pending_scroll_downward  == 0 && downward  == 0) ||
      (screen->pending_scroll_rightward == 0 && rightward == 0)) &&
     !((screen->pending_scroll_downward >= height && downward < 0) ||
       (screen->pending_scroll_downward <= -height && downward > 0) ||
       (screen->pending_scroll_rightward >= width && rightward < 0) ||
       (screen->pending_scroll_rightward <= -width && rightward > 0))) {
    screen->pending_scroll_downward  += downward;
    if(screen->pending_scroll_downward > height)
      screen->pending_scroll_downward = height;
    else if(screen->pending_scroll_downward < -height)
      screen->pending_scroll_downward = -height;

    screen->pending_scroll_rightward += rightward;
    if(screen->pending_scroll_rightward > width)
      screen->pending_scroll_rightward = width;
    else if(screen->pending_scroll_rightward < -width)
      screen->pending_scroll_rightward = -width;
  }
  else {
    vterm_screen_flush_damage(screen);

    screen->pending_scrollrect = rect;
    screen->pending_scroll_downward  = downward;
    screen->pending_scroll_rightward = rightward;
  }

  vterm_scroll_rect(rect, downward, rightward,
      moverect_internal, erase_internal, screen);

  if(screen->damaged.start_row == -1)
    return 1;

  if(rect_contains(&rect, &screen->damaged)) {
    /* Scroll region entirely contains the damage; just move it */
    vterm_rect_move(&screen->damaged, -downward, -rightward);
    rect_clip(&screen->damaged, &rect);
  }
  /* There are a number of possible cases here, but lets restrict this to only
   * the common case where we might actually gain some performance by
   * optimising it. Namely, a vertical scroll that neatly cuts the damage
   * region in half.
   */
  else if(rect.start_col <= screen->damaged.start_col &&
          rect.end_col   >= screen->damaged.end_col &&
          rightward == 0) {
    if(screen->damaged.start_row >= rect.start_row &&
       screen->damaged.start_row  < rect.end_row) {
      screen->damaged.start_row -= downward;
      if(screen->damaged.start_row < rect.start_row)
        screen->damaged.start_row = rect.start_row;
      if(screen->damaged.start_row > rect.end_row)
        screen->damaged.start_row = rect.end_row;
    }
    if(screen->damaged.end_row >= rect.start_row &&
       screen->damaged.end_row  < rect.end_row) {
      screen->damaged.end_row -= downward;
      if(screen->damaged.end_row < rect.start_row)
        screen->damaged.end_row = rect.start_row;
      if(screen->damaged.end_row > rect.end_row)
        screen->damaged.end_row = rect.end_row;
    }
  }
  else {
    DEBUG_LOG("TODO: Just flush and redo damaged=" STRFrect " rect=" STRFrect "\n",
        ARGSrect(screen->damaged), ARGSrect(rect));
  }

  return 1;
}

static int movecursor(VTermPos pos, VTermPos oldpos, int visible, void *user)
{
  VTermScreen *screen = user;

  if(screen->callbacks && screen->callbacks->movecursor)
    return (*screen->callbacks->movecursor)(pos, oldpos, visible, screen->cbdata);

  return 0;
}

static int setpenattr(VTermAttr attr, VTermValue *val, void *user)
{
  VTermScreen *screen = user;

  switch(attr) {
  case VTERM_ATTR_BOLD:
    screen->pen.bold = val->boolean;
    return 1;
  case VTERM_ATTR_UNDERLINE:
    screen->pen.underline = val->number;
    return 1;
  case VTERM_ATTR_ITALIC:
    screen->pen.italic = val->boolean;
    return 1;
  case VTERM_ATTR_BLINK:
    screen->pen.blink = val->boolean;
    return 1;
  case VTERM_ATTR_REVERSE:
    screen->pen.reverse = val->boolean;
    return 1;
  case VTERM_ATTR_CONCEAL:
    screen->pen.conceal = val->boolean;
    return 1;
  case VTERM_ATTR_STRIKE:
    screen->pen.strike = val->boolean;
    return 1;
  case VTERM_ATTR_FONT:
    screen->pen.font = val->number;
    return 1;
  case VTERM_ATTR_FOREGROUND:
    screen->pen.fg = val->color;
    return 1;
  case VTERM_ATTR_BACKGROUND:
    screen->pen.bg = val->color;
    return 1;
  case VTERM_ATTR_SMALL:
    screen->pen.small = val->boolean;
    return 1;
  case VTERM_ATTR_BASELINE:
    screen->pen.baseline = val->number;
    return 1;

  case VTERM_N_ATTRS:
    return 0;
  }

  return 0;
}

static int settermprop(VTermProp prop, VTermValue *val, void *user)
{
  VTermScreen *screen = user;

  switch(prop) {
  case VTERM_PROP_ALTSCREEN:
    if(val->boolean && !screen->buffers[BUFIDX_ALTSCREEN])
      return 0;

    screen->buffer = val->boolean ? screen->buffers[BUFIDX_ALTSCREEN] : screen->buffers[BUFIDX_PRIMARY];
    /* only send a damage event on disable; because during enable there's an
     * erase that sends a damage anyway
     */
    if(!val->boolean)
      damagescreen(screen);
    break;
  case VTERM_PROP_REVERSE:
    screen->global_reverse = val->boolean;
    damagescreen(screen);
    break;
  default:
    ; /* ignore */
  }

  if(screen->callbacks && screen->callbacks->settermprop)
    return (*screen->callbacks->settermprop)(prop, val, screen->cbdata);

  return 1;
}

static int bell(void *user)
{
  VTermScreen *screen = user;

  if(screen->callbacks && screen->callbacks->bell)
    return (*screen->callbacks->bell)(screen->cbdata);

  return 0;
}

/* How many cells are non-blank
 * Returns the position of the first blank cell in the trailing blank end */
static int line_popcount(ScreenCell *buffer, int row, int rows, int cols)
{
  int col = cols - 1;
  while(col >= 0 && buffer[row * cols + col].chars[0] == 0)
    col--;
  return col + 1;
}

#define REFLOW (screen->reflow)

static int reflow_row_end_col(ScreenCell *buffer, const VTermLineInfo *lineinfo,
                              int row, int rows, int cols, int row_end, int partial_row)
{
  if(row == partial_row)
    return line_popcount(buffer, row, rows, cols);
  if(row < row_end && lineinfo && (row + 1) < rows && lineinfo[row + 1].continuation) {
    /* When a double-width glyph wraps onto col 0 of row+1 because only 1 col
     * remained at cols-1, state.c leaves cols-1 unwritten (chars[0] == 0,
     * distinct from an explicit 0x20 space). Exclude that wrap-padding cell so
     * widening does not insert a phantom space before the wide glyph. */
    if(cols >= 2 &&
       buffer[row * cols + cols - 1].chars[0] == 0 &&
       buffer[(row + 1) * cols + 1].chars[0] == (uint32_t)-1) {
      return cols - 1;
    }
    return cols;
  }
  return line_popcount(buffer, row, rows, cols);
}

static bool reflow_is_wide_at(ScreenCell *buffer, int row, int col, int cols)
{
  ScreenCell *cell = &buffer[row * cols + col];
  return (col + 1) < cols &&
         cell->chars[0] != 0 &&
         cell->chars[0] != (uint32_t)-1 &&
         buffer[row * cols + col + 1].chars[0] == (uint32_t)-1;
}

static int reflow_count_rows(ScreenCell *buffer, const VTermLineInfo *lineinfo,
                             int row_start, int row_end, int rows, int old_cols,
                             int new_cols, int partial_row, bool *has_content)
{
  int r = row_start;
  int c = 0;
  while(r <= row_end && c >= reflow_row_end_col(buffer, lineinfo, r, rows, old_cols, row_end, partial_row)) {
    r++;
    c = 0;
  }
  if(r > row_end) {
    *has_content = false;
    return 1;
  }
  *has_content = true;
  int row_count = 1;
  int new_col = 0;
  while(r <= row_end) {
    int end_c = reflow_row_end_col(buffer, lineinfo, r, rows, old_cols, row_end, partial_row);
    if(c >= end_c) {
      r++;
      c = 0;
      continue;
    }
    bool wide = reflow_is_wide_at(buffer, r, c, old_cols);
    int gw = (wide && new_cols >= 2) ? 2 : 1;
    if(new_col + gw > new_cols && new_col > 0) {
      row_count++;
      new_col = 0;
    }
    new_col += gw;
    c += wide ? 2 : 1;
  }
  return row_count;
}

static void fill_sb_cell_from_intcell(const VTermScreen *screen, const ScreenCell *intcell,
                                      int width, VTermScreenCell *cell)
{
  if(!intcell || intcell->chars[0] == (uint32_t)-1) {
    cell->chars[0] = 0;
  }
  else {
    for(int i = 0; i < VTERM_MAX_CHARS_PER_CELL; i++) {
      cell->chars[i] = intcell->chars[i];
      if(!intcell->chars[i])
        break;
    }
  }
  ScreenPen pen = intcell ? intcell->pen : screen->pen;
  cell->attrs.bold      = pen.bold;
  cell->attrs.underline = pen.underline;
  cell->attrs.italic    = pen.italic;
  cell->attrs.blink     = pen.blink;
  cell->attrs.reverse   = pen.reverse ^ screen->global_reverse;
  cell->attrs.conceal   = pen.conceal;
  cell->attrs.strike    = pen.strike;
  cell->attrs.font      = pen.font;
  cell->attrs.small     = pen.small;
  cell->attrs.baseline  = pen.baseline;
  cell->attrs.dwl       = pen.dwl;
  cell->attrs.dhl       = pen.dhl;
  cell->fg              = pen.fg;
  cell->bg              = pen.bg;
  if(intcell && intcell->chars[0] == 0x10eeee)
    cell->chars[14] = intcell->chars[14];
  cell->width = width;
}

static void sb_push_buffer_row(VTermScreen *screen, ScreenCell *buffer, int row,
                               int cols, bool soft_wrapped, int scroll_end_row)
{
  for(int col = 0; col < cols; col++) {
    ScreenCell *intcell = &buffer[row * cols + col];
    int width = reflow_is_wide_at(buffer, row, col, cols) ? 2 : 1;
    fill_sb_cell_from_intcell(screen, intcell, width, &screen->sb_buffer[col]);
  }
  if(screen->callbacks->sb_pushline_sr)
    (screen->callbacks->sb_pushline_sr)(cols, screen->sb_buffer, soft_wrapped, scroll_end_row, screen->cbdata);
  else
    (screen->callbacks->sb_pushline)(cols, screen->sb_buffer, screen->cbdata);
}

/* Advance one reflowed row of width new_cols from (*cur_r, *cur_c) within
 * [row_start..row_end]. Writes into dst_row (ScreenCell[new_cols]) if non-NULL,
 * or into sb_out (VTermScreenCell[new_cols]) if non-NULL. */
static void reflow_emit_one_row(const VTermScreen *screen,
                                ScreenCell *old_buffer, const VTermLineInfo *old_lineinfo,
                                int row_end, int old_rows, int old_cols, int new_cols,
                                int partial_row,
                                int *cur_r, int *cur_c,
                                int target_row, VTermPos old_cursor, VTermPos *new_cursor,
                                ScreenCell *dst_row, VTermScreenCell *sb_out)
{
  int r = *cur_r;
  int c = *cur_c;
  int new_col = 0;

  while(r <= row_end && new_col < new_cols) {
    int end_c = reflow_row_end_col(old_buffer, old_lineinfo, r, old_rows, old_cols, row_end, partial_row);
    if(c >= end_c) {
      if(old_cursor.row == r && old_cursor.col >= c && new_cursor->row == -1) {
        new_cursor->row = target_row;
        new_cursor->col = old_cursor.col - c + new_col;
        if(new_cursor->col >= new_cols)
          new_cursor->col = new_cols - 1;
      }
      r++;
      c = 0;
      continue;
    }

    bool wide = reflow_is_wide_at(old_buffer, r, c, old_cols);
    int gw = (wide && new_cols >= 2) ? 2 : 1;
    if(new_col + gw > new_cols && new_col > 0)
      break;

    ScreenCell *src = &old_buffer[r * old_cols + c];
    if(dst_row) {
      if(src->chars[0] == (uint32_t)-1)
        clearcell(screen, &dst_row[new_col]);
      else
        dst_row[new_col] = *src;
      if(gw == 2)
        dst_row[new_col + 1] = old_buffer[r * old_cols + c + 1];
    }
    if(sb_out) {
      fill_sb_cell_from_intcell(screen, src, gw, &sb_out[new_col]);
      if(gw == 2)
        fill_sb_cell_from_intcell(screen, NULL, 1, &sb_out[new_col + 1]);
    }

    if(old_cursor.row == r && old_cursor.col == c) {
      new_cursor->row = target_row;
      new_cursor->col = new_col;
    }
    else if(wide && old_cursor.row == r && old_cursor.col == c + 1) {
      new_cursor->row = target_row;
      new_cursor->col = (gw == 2) ? (new_col + 1) : new_col;
    }

    new_col += gw;
    c += wide ? 2 : 1;
  }

  /* Consume any exhausted trailing row(s) so cursor positions in trailing
   * blank columns land on this emitted row rather than an extra row. */
  while(r <= row_end) {
    int end_c = reflow_row_end_col(old_buffer, old_lineinfo, r, old_rows, old_cols, row_end, partial_row);
    if(c < end_c)
      break;
    if(old_cursor.row == r && old_cursor.col >= c && new_cursor->row == -1) {
      new_cursor->row = target_row;
      new_cursor->col = old_cursor.col - c + new_col;
      if(new_cursor->col >= new_cols)
        new_cursor->col = new_cols - 1;
    }
    r++;
    c = 0;
  }

  if(dst_row) {
    for(int col = new_col; col < new_cols; col++)
      clearcell(screen, &dst_row[col]);
  }
  if(sb_out) {
    for(int col = new_col; col < new_cols; col++)
      fill_sb_cell_from_intcell(screen, NULL, 1, &sb_out[col]);
  }

  *cur_r = r;
  *cur_c = c;
}

static void resize_buffer(VTermScreen *screen, int bufidx, int new_rows, int new_cols, bool active, VTermStateFields *statefields)
{
  int old_rows = screen->rows;
  int old_cols = screen->cols;

  ScreenCell *old_buffer = screen->buffers[bufidx];
  VTermLineInfo *old_lineinfo = statefields->lineinfos[bufidx];

  ScreenCell *new_buffer = vterm_allocator_malloc(screen->vt, sizeof(ScreenCell) * new_rows * new_cols);
  VTermLineInfo *new_lineinfo = vterm_allocator_malloc(screen->vt, sizeof(new_lineinfo[0]) * new_rows);

  int old_row = old_rows - 1;
  int new_row = new_rows - 1;

  VTermPos old_cursor = statefields->pos;
  VTermPos new_cursor = { -1, -1 };

#ifdef DEBUG_REFLOW
  fprintf(stderr, "Resizing from %dx%d to %dx%d; cursor was at (%d,%d)\n",
      old_cols, old_rows, new_cols, new_rows, old_cursor.col, old_cursor.row);
#endif

  /* Keep track of the final row that is knonw to be blank, so we know what
   * spare space we have for scrolling into
   */
  int final_blank_row = new_rows;

  while(old_row >= 0) {
    int old_row_end = old_row;
    /* TODO: Stop if dwl or dhl */
    /* HAVEN PATCH (#533): stop the chain walk AT row 0, never below it.
     * lineinfo[0].continuation == 1 is a normal state — a soft-wrapped line
     * whose head has scrolled into scrollback leaves its continuation row on
     * top — and the upstream `old_row >= 0` guard walks old_row to -1 in
     * that state. old_row_start = -1 then makes the copy below read
     * old_buffer[-old_cols]: a heap underflow that segfaults whenever the
     * buffer is mmap-backed (large screens). The chain's true head lives in
     * scrollback, which this walk can never reach, so treating row 0 as the
     * chain start loses nothing. Reproduced under ASan with the exact
     * reporter stack (resize_buffer <- resize <- on_resize). */

    while(REFLOW && old_lineinfo && old_row > 0 && old_lineinfo[old_row].continuation)
      old_row--;
    int old_row_start = old_row;

    int width = 0;
    int new_height = 1;
    if(REFLOW) {
      bool has_content = false;
      new_height = reflow_count_rows(old_buffer, old_lineinfo, old_row_start, old_row_end,
                                     old_rows, old_cols, new_cols, -1, &has_content);
      width = has_content ? 1 : 0;
    }
    else {
      width = line_popcount(old_buffer, old_row_start, old_rows, old_cols);
      new_height = 1;
    }

    if(final_blank_row == (new_row + 1) && width == 0)
      final_blank_row = new_row;

    int new_row_end = new_row;
    int new_row_start = new_row - new_height + 1;

    old_row = old_row_start;
    int old_col = 0;

    int spare_rows = new_rows - final_blank_row;

    if(new_row_start < 0 && /* we'd fall off the top */
        spare_rows >= 0 && /* we actually have spare rows */
        (!active || new_cursor.row == -1 || (new_cursor.row - new_row_start) < new_rows))
    {
      /* Attempt to scroll content down into the blank rows at the bottom to
       * make it fit
       */
      int downwards = -new_row_start;
      if(downwards > spare_rows)
        downwards = spare_rows;
      int rowcount = new_rows - downwards;

#ifdef DEBUG_REFLOW
      fprintf(stderr, "  scroll %d rows +%d downwards\n", rowcount, downwards);
#endif

      memmove(&new_buffer[downwards * new_cols], &new_buffer[0],   rowcount * new_cols * sizeof(ScreenCell));
      memmove(&new_lineinfo[downwards],          &new_lineinfo[0], rowcount            * sizeof(new_lineinfo[0]));

      new_row += downwards;
      new_row_start += downwards;
      new_row_end += downwards;

      if(new_cursor.row >= 0)
        new_cursor.row += downwards;

      final_blank_row += downwards;
    }

#ifdef DEBUG_REFLOW
    fprintf(stderr, "  rows [%d..%d] <- [%d..%d] width=%d\n",
        new_row_start, new_row_end, old_row_start, old_row_end, width);
#endif

    if(new_row_start < 0) {
      if(!REFLOW || new_row < 0) {
        /* Entire chain falls above row 0: keep old_row = old_row_end so the
         * scrollback push loop below emits every row of this chain instead of
         * dropping old_row_start+1..old_row_end. */
        if(old_row_start <= old_cursor.row && old_cursor.row <= old_row_end) {
          new_cursor.row = 0;
          new_cursor.col = old_cursor.col < new_cols ? old_cursor.col : new_cols - 1;
        }
        old_row = old_row_end;
        break;
      }

      /* Chain straddles row 0 (new_row_start < 0 <= new_row_end).
       * Push rows 0..old_row_start-1 plus the top (-new_row_start) reflowed
       * rows of this chain to scrollback, and place the bottom (new_row_end+1)
       * reflowed rows onto new_buffer[0..new_row_end] with continuation=1. */
      int skip_rows = -new_row_start;
      bool can_push_sb = (bufidx == BUFIDX_PRIMARY && screen->callbacks &&
                          (screen->callbacks->sb_pushline_sr || screen->callbacks->sb_pushline));
      if(can_push_sb) {
        for(int row = 0; row < old_row_start; row++) {
          bool soft_wrapped = old_lineinfo && (row + 1) < old_rows && old_lineinfo[row + 1].continuation != 0;
          sb_push_buffer_row(screen, old_buffer, row, old_cols, soft_wrapped, old_rows);
        }
      }

      int cur_r = old_row_start;
      int cur_c = 0;
      for(int s = 0; s < skip_rows; s++) {
        VTermPos skipped_cursor = { -1, -1 };
        reflow_emit_one_row(screen, old_buffer, old_lineinfo, old_row_end,
                            old_rows, old_cols, new_cols, -1, &cur_r, &cur_c,
                            0, old_cursor, &skipped_cursor,
                            NULL, can_push_sb ? screen->sb_buffer : NULL);
        if(skipped_cursor.row != -1 && new_cursor.row == -1) {
          new_cursor.row = 0;
          new_cursor.col = old_cursor.col < new_cols ? old_cursor.col : new_cols - 1;
        }
        if(can_push_sb) {
          if(screen->callbacks->sb_pushline_sr)
            (screen->callbacks->sb_pushline_sr)(new_cols, screen->sb_buffer, true, old_rows, screen->cbdata);
          else
            (screen->callbacks->sb_pushline)(new_cols, screen->sb_buffer, screen->cbdata);
        }
      }
      if(bufidx == BUFIDX_PRIMARY && active)
        statefields->pos.row -= (old_row_start + skip_rows);

      for(new_row = 0; new_row <= new_row_end; new_row++) {
        reflow_emit_one_row(screen, old_buffer, old_lineinfo, old_row_end,
                            old_rows, old_cols, new_cols, -1, &cur_r, &cur_c,
                            new_row, old_cursor, &new_cursor,
                            &new_buffer[new_row * new_cols], NULL);
        new_lineinfo[new_row] = (VTermLineInfo){ .continuation = 1 };
      }

      old_row = -1;
      new_row = -1;
      break;
    }

    if(REFLOW) {
      int cur_r = old_row_start;
      int cur_c = 0;
      for(new_row = new_row_start; new_row <= new_row_end; new_row++) {
        reflow_emit_one_row(screen, old_buffer, old_lineinfo, old_row_end,
                            old_rows, old_cols, new_cols, -1, &cur_r, &cur_c,
                            new_row, old_cursor, &new_cursor,
                            &new_buffer[new_row * new_cols], NULL);
        new_lineinfo[new_row] = (VTermLineInfo){ .continuation = (new_row > new_row_start) };
      }
    }
    else {
      for(new_row = new_row_start, old_row = old_row_start; new_row <= new_row_end; new_row++) {
        int count = width >= new_cols ? new_cols : width;
        width -= count;

        int new_col = 0;

        while(count) {
          new_buffer[new_row * new_cols + new_col] = old_buffer[old_row * old_cols + old_col];

          if(old_cursor.row == old_row && old_cursor.col == old_col)
            new_cursor.row = new_row, new_cursor.col = new_col;

          old_col++;
          if(old_col == old_cols) {
            old_row++;
            new_col++;
            break;
          }

          new_col++;
          count--;
        }

        if(old_cursor.row == old_row && old_cursor.col >= old_col) {
          new_cursor.row = new_row, new_cursor.col = (old_cursor.col - old_col + new_col);
          if(new_cursor.col >= new_cols)
            new_cursor.col = new_cols-1;
        }

        while(new_col < new_cols) {
          clearcell(screen, &new_buffer[new_row * new_cols + new_col]);
          new_col++;
        }

        new_lineinfo[new_row] = (VTermLineInfo){ .continuation = (new_row > new_row_start) };
      }
    }

    old_row = old_row_start - 1;
    new_row = new_row_start - 1;
  }

  if(old_cursor.row <= old_row) {
    /* cursor would have moved entirely off the top of the screen; lets just
     * bring it within range */
    new_cursor.row = 0, new_cursor.col = old_cursor.col;
    if(new_cursor.col >= new_cols)
      new_cursor.col = new_cols-1;
  }

  /* We really expect the cursor position to be set by now.
   *
   * HAVEN PATCH (#517, #526): upstream calls abort() here. In a library linked
   * into an app that is not a diagnostic, it is the app vanishing mid-session
   * with no exception and nothing to catch — reported twice as "Haven just
   * closes", once about a second after connecting.
   *
   * The condition means the reflow walk above never found the old cursor while
   * rebuilding the grid. That is a bug worth knowing about, but the cursor
   * being somewhere defensible is a complete recovery: the grid itself is
   * already rebuilt correctly by this point, and the next thing the remote
   * draws will move the cursor anyway. Losing the cursor position is not worth
   * losing the session over.
   *
   * Clamped to the old position where it is representable, so a resize that
   * hits this keeps the cursor near where the user left it rather than jumping
   * to the corner. */
  if(active && (new_cursor.row == -1 || new_cursor.col == -1)) {
    fprintf(stderr, "screen_resize failed to update cursor position; clamping\n");
    if(new_cursor.row == -1)
      new_cursor.row = old_cursor.row < new_rows ? old_cursor.row : new_rows - 1;
    if(new_cursor.col == -1)
      new_cursor.col = old_cursor.col < new_cols ? old_cursor.col : new_cols - 1;
    if(new_cursor.row < 0) new_cursor.row = 0;
    if(new_cursor.col < 0) new_cursor.col = 0;
  }

  if(old_row >= 0 && bufidx == BUFIDX_PRIMARY) {
    /* Push spare lines to scrollback buffer */
    if(screen->callbacks && (screen->callbacks->sb_pushline_sr || screen->callbacks->sb_pushline))
      for(int row = 0; row <= old_row; row++) {
        bool soft_wrapped = old_lineinfo && (row + 1) < old_rows && old_lineinfo[row + 1].continuation != 0;
        sb_push_buffer_row(screen, old_buffer, row, old_cols, soft_wrapped, old_rows);
      }
    if(active)
      statefields->pos.row -= (old_row + 1);
  }
  if(new_row >= 0 && bufidx == BUFIDX_PRIMARY &&
      screen->callbacks && screen->callbacks->sb_popline) {
    /* Try to backfill rows by popping scrollback buffer
     *
     * HAVEN PATCH (#478): upstream pops at old_cols and then copies only
     * min(old_cols, new_cols) columns into the new row — the popped line has
     * already been removed from the scrollback store, so on any resize where
     * rows grow while columns shrink (rotation, a compound pinch resize)
     * everything past new_cols was silently destroyed. The reflow walk above
     * only covers live screen rows, never popped ones.
     *
     * Pop at new_cols instead: the store keeps ownership of content that
     * does not fit, handing back at most a row's worth (Haven's store
     * re-queues the overflow as a soft-wrapped line, so the next pop
     * naturally continues the same line upward). sb_buffer is allocated to
     * max(old_cols, new_cols), so the narrower request always fits. */
    while(new_row >= 0) {
      int pop_res = screen->callbacks->sb_popline(new_cols, screen->sb_buffer, screen->cbdata);
      if(!pop_res)
        break;

      VTermPos pos = { .row = new_row };
      for(pos.col = 0; pos.col < new_cols; ) {
        VTermScreenCell *src = &screen->sb_buffer[pos.col];
        ScreenCell *dst = &new_buffer[pos.row * new_cols + pos.col];
        int step = src->width;
        if(step < 1)
          step = 1;

        for(int i = 0; i < VTERM_MAX_CHARS_PER_CELL; i++) {
          dst->chars[i] = src->chars[i];
          if(!src->chars[i])
            break;
        }

        dst->pen.bold      = src->attrs.bold;
        dst->pen.underline = src->attrs.underline;
        dst->pen.italic    = src->attrs.italic;
        dst->pen.blink     = src->attrs.blink;
        dst->pen.reverse   = src->attrs.reverse ^ screen->global_reverse;
        dst->pen.conceal   = src->attrs.conceal;
        dst->pen.strike    = src->attrs.strike;
        dst->pen.font      = src->attrs.font;
        dst->pen.small     = src->attrs.small;
        dst->pen.baseline  = src->attrs.baseline;

        dst->pen.fg = src->fg;
        dst->pen.bg = src->bg;

        /* Inline images (#583): the chars[] scan above stops at the NUL at
         * index 4, so the image id at index 14 would not survive the copy. */
        if(src->chars[0] == 0x10eeee) dst->chars[14] = src->chars[14];

        if(src->width == 2 && pos.col < (new_cols-1))
          (dst + 1)->chars[0] = (uint32_t) -1;

        pos.col += step;
      }
      for( ; pos.col < new_cols; pos.col++)
        clearcell(screen, &new_buffer[pos.row * new_cols + pos.col]);
      new_lineinfo[pos.row] = (VTermLineInfo){ 0 };
      if(pop_res == 2 && (pos.row + 1) < new_rows) {
        new_lineinfo[pos.row + 1].continuation = 1;
        int pop_end = line_popcount(new_buffer, pos.row, new_rows, new_cols);
        if(REFLOW && pop_end < new_cols) {
          int chain_end = pos.row + 1;
          while((chain_end + 1) < new_rows && new_lineinfo[chain_end + 1].continuation)
            chain_end++;
          int avail_rows = chain_end - pos.row + 1;
          ScreenCell *tmp_chain = vterm_allocator_malloc(screen->vt, sizeof(ScreenCell) * avail_rows * new_cols);
          VTermLineInfo *tmp_lineinfo = vterm_allocator_malloc(screen->vt, sizeof(VTermLineInfo) * avail_rows);
          memcpy(tmp_chain, &new_buffer[pos.row * new_cols], sizeof(ScreenCell) * avail_rows * new_cols);
          memcpy(tmp_lineinfo, &new_lineinfo[pos.row], sizeof(VTermLineInfo) * avail_rows);

          bool merged_has_content = false;
          int merged_rows = reflow_count_rows(tmp_chain, tmp_lineinfo, 0, avail_rows - 1,
                                              avail_rows, new_cols, new_cols, 0, &merged_has_content);
          if(merged_rows <= avail_rows) {
            int start_dst_row = chain_end - merged_rows + 1;
            bool cur_in_chain = (new_cursor.row >= pos.row && new_cursor.row <= chain_end);
            VTermPos rel_old_cur = cur_in_chain
              ? (VTermPos){ new_cursor.row - pos.row, new_cursor.col }
              : (VTermPos){ -1, -1 };
            VTermPos rel_new_cur = { -1, -1 };
            int cur_r = 0;
            int cur_c = 0;
            for(int dst_r = start_dst_row; dst_r <= chain_end; dst_r++) {
              reflow_emit_one_row(screen, tmp_chain, tmp_lineinfo, avail_rows - 1,
                                  avail_rows, new_cols, new_cols, 0, &cur_r, &cur_c,
                                  dst_r, rel_old_cur, &rel_new_cur,
                                  &new_buffer[dst_r * new_cols], NULL);
              new_lineinfo[dst_r] = (VTermLineInfo){ .continuation = (dst_r > start_dst_row) };
            }
            if(cur_in_chain && rel_new_cur.row != -1)
              new_cursor = rel_new_cur;

            if(start_dst_row > pos.row) {
              for(int col = 0; col < new_cols; col++)
                clearcell(screen, &new_buffer[pos.row * new_cols + col]);
              new_lineinfo[pos.row] = (VTermLineInfo){ 0 };
              vterm_allocator_free(screen->vt, tmp_chain);
              vterm_allocator_free(screen->vt, tmp_lineinfo);
              continue;
            }
          }
          vterm_allocator_free(screen->vt, tmp_chain);
          vterm_allocator_free(screen->vt, tmp_lineinfo);
        }
      }
      new_row--;

      if(active)
        statefields->pos.row++;
    }
  }
  if(new_row >= 0) {
    /* Scroll new rows back up to the top and fill in blanks at the bottom */
    int moverows = new_rows - new_row - 1;
    memmove(&new_buffer[0], &new_buffer[(new_row + 1) * new_cols], moverows * new_cols * sizeof(ScreenCell));
    memmove(&new_lineinfo[0], &new_lineinfo[new_row + 1], moverows * sizeof(new_lineinfo[0]));

    new_cursor.row -= (new_row + 1);

    for(new_row = moverows; new_row < new_rows; new_row++) {
      for(int col = 0; col < new_cols; col++)
        clearcell(screen, &new_buffer[new_row * new_cols + col]);
      new_lineinfo[new_row] = (VTermLineInfo){ 0 };
    }
  }

  /* Inline images (#583): images anchored on the old grid move by the cursor
   * delta; upstream 0.3.9 measures it the same way. */
  if(screen->callbacks && screen->callbacks->image_resize)
    screen->callbacks->image_resize(bufidx,
        new_cursor.row - old_cursor.row,
        new_rows, new_cols, screen->cbdata);

  vterm_allocator_free(screen->vt, old_buffer);
  screen->buffers[bufidx] = new_buffer;

  vterm_allocator_free(screen->vt, old_lineinfo);
  statefields->lineinfos[bufidx] = new_lineinfo;

  if(active)
    statefields->pos = new_cursor;

  return;
}

static int resize(int new_rows, int new_cols, VTermStateFields *fields, void *user)
{
  VTermScreen *screen = user;

  int altscreen_active = (screen->buffers[BUFIDX_ALTSCREEN] && screen->buffer == screen->buffers[BUFIDX_ALTSCREEN]);

  int old_rows = screen->rows;
  int old_cols = screen->cols;

  if(new_cols > old_cols) {
    /* Ensure that ->sb_buffer is large enough for a new or and old row */
    if(screen->sb_buffer)
      vterm_allocator_free(screen->vt, screen->sb_buffer);

    screen->sb_buffer = vterm_allocator_malloc(screen->vt, sizeof(VTermScreenCell) * new_cols);
  }

  resize_buffer(screen, 0, new_rows, new_cols, !altscreen_active, fields);
  if(screen->buffers[BUFIDX_ALTSCREEN])
    resize_buffer(screen, 1, new_rows, new_cols, altscreen_active, fields);
  else if(new_rows != old_rows) {
    /* We don't need a full resize of the altscreen because it isn't enabled
     * but we should at least keep the lineinfo the right size */
    vterm_allocator_free(screen->vt, fields->lineinfos[BUFIDX_ALTSCREEN]);

    VTermLineInfo *new_lineinfo = vterm_allocator_malloc(screen->vt, sizeof(new_lineinfo[0]) * new_rows);
    for(int row = 0; row < new_rows; row++)
      new_lineinfo[row] = (VTermLineInfo){ 0 };

    fields->lineinfos[BUFIDX_ALTSCREEN] = new_lineinfo;
  }

  screen->buffer = altscreen_active ? screen->buffers[BUFIDX_ALTSCREEN] : screen->buffers[BUFIDX_PRIMARY];

  screen->rows = new_rows;
  screen->cols = new_cols;

  if(new_cols <= old_cols) {
    if(screen->sb_buffer)
      vterm_allocator_free(screen->vt, screen->sb_buffer);

    screen->sb_buffer = vterm_allocator_malloc(screen->vt, sizeof(VTermScreenCell) * new_cols);
  }

  /* Discard pending damage/scroll coordinates from the old dimensions. */
  screen->pending_scrollrect.start_row = -1;
  screen->damaged.start_row = -1;

  /* TODO: Maaaaybe we can optimise this if there's no reflow happening */
  damagescreen(screen);

  if(screen->callbacks && screen->callbacks->resize)
    return (*screen->callbacks->resize)(new_rows, new_cols, screen->cbdata);

  return 1;
}

static int setlineinfo(int row, const VTermLineInfo *newinfo, const VTermLineInfo *oldinfo, void *user)
{
  VTermScreen *screen = user;

  if(newinfo->doublewidth != oldinfo->doublewidth ||
     newinfo->doubleheight != oldinfo->doubleheight) {
    for(int col = 0; col < screen->cols; col++) {
      ScreenCell *cell = getcell(screen, row, col);
      cell->pen.dwl = newinfo->doublewidth;
      cell->pen.dhl = newinfo->doubleheight;
    }

    VTermRect rect = {
      .start_row = row,
      .end_row   = row + 1,
      .start_col = 0,
      .end_col   = vterm_line_width(screen->cols, newinfo->doublewidth),
    };
    damagerect(screen, rect);

    if(rect.end_col < screen->cols) {
      rect.start_col = rect.end_col;
      rect.end_col   = screen->cols;

      erase_internal(rect, 0, user);
    }
  }

  return 1;
}

static int sb_clear(void *user) {
  VTermScreen *screen = user;

  if(screen->callbacks && screen->callbacks->sb_clear)
    if((*screen->callbacks->sb_clear)(screen->cbdata))
      return 1;

  return 0;
}

static VTermStateCallbacks state_cbs = {
  .putglyph    = &putglyph,
  .movecursor  = &movecursor,
  .scrollrect  = &scrollrect,
  .erase       = &erase,
  .setpenattr  = &setpenattr,
  .settermprop = &settermprop,
  .bell        = &bell,
  .resize      = &resize,
  .setlineinfo = &setlineinfo,
  .sb_clear    = &sb_clear,
};

static VTermScreen *screen_new(VTerm *vt)
{
  VTermState *state = vterm_obtain_state(vt);
  if(!state)
    return NULL;

  VTermScreen *screen = vterm_allocator_malloc(vt, sizeof(VTermScreen));
  int rows, cols;

  vterm_get_size(vt, &rows, &cols);

  screen->vt = vt;
  screen->state = state;

  screen->damage_merge = VTERM_DAMAGE_CELL;
  screen->damaged.start_row = -1;
  screen->pending_scrollrect.start_row = -1;

  screen->rows = rows;
  screen->cols = cols;

  screen->global_reverse = false;
  screen->reflow = false;

  screen->callbacks = NULL;
  screen->cbdata    = NULL;

  screen->buffers[BUFIDX_PRIMARY] = alloc_buffer(screen, rows, cols);

  screen->buffer = screen->buffers[BUFIDX_PRIMARY];

  screen->sb_buffer = vterm_allocator_malloc(screen->vt, sizeof(VTermScreenCell) * cols);

  vterm_state_set_callbacks(screen->state, &state_cbs, screen);

  return screen;
}

INTERNAL void vterm_screen_free(VTermScreen *screen)
{
  vterm_allocator_free(screen->vt, screen->buffers[BUFIDX_PRIMARY]);
  if(screen->buffers[BUFIDX_ALTSCREEN])
    vterm_allocator_free(screen->vt, screen->buffers[BUFIDX_ALTSCREEN]);

  vterm_allocator_free(screen->vt, screen->sb_buffer);

  vterm_allocator_free(screen->vt, screen);
}

void vterm_screen_reset(VTermScreen *screen, int hard)
{
  screen->damaged.start_row = -1;
  screen->pending_scrollrect.start_row = -1;
  vterm_state_reset(screen->state, hard);
  vterm_screen_flush_damage(screen);
}

static size_t _get_chars(const VTermScreen *screen, const int utf8, void *buffer, size_t len, const VTermRect rect)
{
  size_t outpos = 0;
  int padding = 0;

#define PUT(c)                                             \
  if(utf8) {                                               \
    size_t thislen = utf8_seqlen(c);                       \
    if(buffer && outpos + thislen <= len)                  \
      outpos += fill_utf8((c), (char *)buffer + outpos);   \
    else                                                   \
      outpos += thislen;                                   \
  }                                                        \
  else {                                                   \
    if(buffer && outpos + 1 <= len)                        \
      ((uint32_t*)buffer)[outpos++] = (c);                 \
    else                                                   \
      outpos++;                                            \
  }

  int start_row = rect.start_row < 0 ? 0 : rect.start_row;
  int end_row   = rect.end_row > screen->rows ? screen->rows : rect.end_row;
  int start_col = rect.start_col < 0 ? 0 : rect.start_col;
  int end_col   = rect.end_col > screen->cols ? screen->cols : rect.end_col;

  for(int row = start_row; row < end_row; row++) {
    for(int col = start_col; col < end_col; col++) {
      ScreenCell *cell = getcell(screen, row, col);
      if(!cell)
        continue;

      if(cell->chars[0] == 0)
        // Erased cell, might need a space
        padding++;
      else if(cell->chars[0] == (uint32_t)-1)
        // Gap behind a double-width char, do nothing
        ;
      else {
        while(padding) {
          PUT(UNICODE_SPACE);
          padding--;
        }
        for(int i = 0; i < VTERM_MAX_CHARS_PER_CELL && cell->chars[i]; i++) {
          PUT(cell->chars[i]);
        }
      }
    }

    if(row < end_row - 1) {
      PUT(UNICODE_LINEFEED);
      padding = 0;
    }
  }

  return outpos;
}

size_t vterm_screen_get_chars(const VTermScreen *screen, uint32_t *chars, size_t len, const VTermRect rect)
{
  return _get_chars(screen, 0, chars, len, rect);
}

size_t vterm_screen_get_text(const VTermScreen *screen, char *str, size_t len, const VTermRect rect)
{
  return _get_chars(screen, 1, str, len, rect);
}

/* Copy internal to external representation of a screen cell */
int vterm_screen_get_cell(const VTermScreen *screen, VTermPos pos, VTermScreenCell *cell)
{
  ScreenCell *intcell = getcell(screen, pos.row, pos.col);
  if(!intcell)
    return 0;

  if(intcell->chars[0] == (uint32_t)-1) {
    cell->chars[0] = 0;
  }
  else {
    for(int i = 0; i < VTERM_MAX_CHARS_PER_CELL; i++) {
      cell->chars[i] = intcell->chars[i];
      if(!intcell->chars[i])
        break;
    }
  }

  cell->attrs.bold      = intcell->pen.bold;
  cell->attrs.underline = intcell->pen.underline;
  cell->attrs.italic    = intcell->pen.italic;
  cell->attrs.blink     = intcell->pen.blink;
  cell->attrs.reverse   = intcell->pen.reverse ^ screen->global_reverse;
  cell->attrs.conceal   = intcell->pen.conceal;
  cell->attrs.strike    = intcell->pen.strike;
  cell->attrs.font      = intcell->pen.font;
  cell->attrs.small     = intcell->pen.small;
  cell->attrs.baseline  = intcell->pen.baseline;

  cell->attrs.dwl = intcell->pen.dwl;
  cell->attrs.dhl = intcell->pen.dhl;

  cell->fg = intcell->pen.fg;
  cell->bg = intcell->pen.bg;

  /* Inline images (#583): the image id lives past the chars[] NUL, so the
   * loop above never reaches it; pass it through from index 14. */
  if(intcell->chars[0] == 0x10eeee) cell->chars[14] = intcell->chars[14];

  if(pos.col < (screen->cols - 1) &&
     getcell(screen, pos.row, pos.col + 1)->chars[0] == (uint32_t)-1)
    cell->width = 2;
  else
    cell->width = 1;

  return 1;
}

int vterm_screen_is_eol(const VTermScreen *screen, VTermPos pos)
{
  if(pos.row < 0 || pos.row >= screen->rows)
    return 1;
  if(pos.col < 0)
    pos.col = 0;

  /* This cell is EOL if this and every cell to the right is black */
  for(; pos.col < screen->cols; pos.col++) {
    ScreenCell *cell = getcell(screen, pos.row, pos.col);
    if(cell && cell->chars[0] != 0)
      return 0;
  }

  return 1;
}

VTermScreen *vterm_obtain_screen(VTerm *vt)
{
  if(vt->screen)
    return vt->screen;

  VTermScreen *screen = screen_new(vt);
  vt->screen = screen;

  return screen;
}

void vterm_screen_enable_reflow(VTermScreen *screen, bool reflow)
{
  screen->reflow = reflow;
}

#undef vterm_screen_set_reflow
void vterm_screen_set_reflow(VTermScreen *screen, bool reflow)
{
  vterm_screen_enable_reflow(screen, reflow);
}

void vterm_screen_enable_altscreen(VTermScreen *screen, int altscreen)
{
  if(!screen->buffers[BUFIDX_ALTSCREEN] && altscreen) {
    int rows, cols;
    vterm_get_size(screen->vt, &rows, &cols);

    screen->buffers[BUFIDX_ALTSCREEN] = alloc_buffer(screen, rows, cols);
  }
}

void vterm_screen_set_callbacks(VTermScreen *screen, const VTermScreenCallbacks *callbacks, void *user)
{
  screen->callbacks = callbacks;
  screen->cbdata = user;
}

void *vterm_screen_get_cbdata(VTermScreen *screen)
{
  return screen->cbdata;
}

void vterm_screen_set_unrecognised_fallbacks(VTermScreen *screen, const VTermStateFallbacks *fallbacks, void *user)
{
  vterm_state_set_unrecognised_fallbacks(screen->state, fallbacks, user);
}

void *vterm_screen_get_unrecognised_fbdata(VTermScreen *screen)
{
  return vterm_state_get_unrecognised_fbdata(screen->state);
}

void vterm_screen_flush_damage(VTermScreen *screen)
{
  if(screen->pending_scrollrect.start_row != -1) {
    vterm_scroll_rect(screen->pending_scrollrect, screen->pending_scroll_downward, screen->pending_scroll_rightward,
        moverect_user, erase_user, screen);

    screen->pending_scrollrect.start_row = -1;
  }

  if(screen->damaged.start_row != -1) {
    if(screen->callbacks && screen->callbacks->damage)
      (*screen->callbacks->damage)(screen->damaged, screen->cbdata);

    screen->damaged.start_row = -1;
  }
}

void vterm_screen_set_damage_merge(VTermScreen *screen, VTermDamageSize size)
{
  vterm_screen_flush_damage(screen);
  screen->damage_merge = size;
}

static int attrs_differ(VTermAttrMask attrs, ScreenCell *a, ScreenCell *b)
{
  if((attrs & VTERM_ATTR_BOLD_MASK)       && (a->pen.bold != b->pen.bold))
    return 1;
  if((attrs & VTERM_ATTR_UNDERLINE_MASK)  && (a->pen.underline != b->pen.underline))
    return 1;
  if((attrs & VTERM_ATTR_ITALIC_MASK)     && (a->pen.italic != b->pen.italic))
    return 1;
  if((attrs & VTERM_ATTR_BLINK_MASK)      && (a->pen.blink != b->pen.blink))
    return 1;
  if((attrs & VTERM_ATTR_REVERSE_MASK)    && (a->pen.reverse != b->pen.reverse))
    return 1;
  if((attrs & VTERM_ATTR_CONCEAL_MASK)    && (a->pen.conceal != b->pen.conceal))
    return 1;
  if((attrs & VTERM_ATTR_STRIKE_MASK)     && (a->pen.strike != b->pen.strike))
    return 1;
  if((attrs & VTERM_ATTR_FONT_MASK)       && (a->pen.font != b->pen.font))
    return 1;
  if((attrs & VTERM_ATTR_FOREGROUND_MASK) && !vterm_color_is_equal(&a->pen.fg, &b->pen.fg))
    return 1;
  if((attrs & VTERM_ATTR_BACKGROUND_MASK) && !vterm_color_is_equal(&a->pen.bg, &b->pen.bg))
    return 1;
  if((attrs & VTERM_ATTR_SMALL_MASK)    && (a->pen.small != b->pen.small))
    return 1;
  if((attrs & VTERM_ATTR_BASELINE_MASK)    && (a->pen.baseline != b->pen.baseline))
    return 1;

  return 0;
}

int vterm_screen_get_attrs_extent(const VTermScreen *screen, VTermRect *extent, VTermPos pos, VTermAttrMask attrs)
{
  ScreenCell *target = getcell(screen, pos.row, pos.col);
  if(!target)
    return 0;

  extent->start_row = pos.row;
  extent->end_row   = pos.row + 1;

  if(extent->start_col < 0)
    extent->start_col = 0;
  if(extent->end_col < 0 || extent->end_col > screen->cols)
    extent->end_col = screen->cols;

  int col;

  for(col = pos.col - 1; col >= extent->start_col; col--) {
    ScreenCell *cell = getcell(screen, pos.row, col);
    if(!cell || attrs_differ(attrs, target, cell))
      break;
  }
  extent->start_col = col + 1;

  for(col = pos.col + 1; col < extent->end_col; col++) {
    ScreenCell *cell = getcell(screen, pos.row, col);
    if(!cell || attrs_differ(attrs, target, cell))
      break;
  }
  extent->end_col = col - 1;

  return 1;
}

void vterm_screen_convert_color_to_rgb(const VTermScreen *screen, VTermColor *col)
{
  vterm_state_convert_color_to_rgb(screen->state, col);
}

static void reset_default_colours(VTermScreen *screen, ScreenCell *buffer)
{
  for(int row = 0; row <= screen->rows - 1; row++)
    for(int col = 0; col <= screen->cols - 1; col++) {
      ScreenCell *cell = &buffer[row * screen->cols + col];
      if(VTERM_COLOR_IS_DEFAULT_FG(&cell->pen.fg))
        cell->pen.fg = screen->pen.fg;
      if(VTERM_COLOR_IS_DEFAULT_BG(&cell->pen.bg))
        cell->pen.bg = screen->pen.bg;
    }
}

void vterm_screen_set_default_colors(VTermScreen *screen, const VTermColor *default_fg, const VTermColor *default_bg)
{
  vterm_state_set_default_colors(screen->state, default_fg, default_bg);

  if(default_fg && VTERM_COLOR_IS_DEFAULT_FG(&screen->pen.fg)) {
    screen->pen.fg = *default_fg;
    screen->pen.fg.type = (screen->pen.fg.type & ~VTERM_COLOR_DEFAULT_MASK)
                        | VTERM_COLOR_DEFAULT_FG;
  }

  if(default_bg && VTERM_COLOR_IS_DEFAULT_BG(&screen->pen.bg)) {
    screen->pen.bg = *default_bg;
    screen->pen.bg.type = (screen->pen.bg.type & ~VTERM_COLOR_DEFAULT_MASK)
                        | VTERM_COLOR_DEFAULT_BG;
  }

  reset_default_colours(screen, screen->buffers[0]);
  if(screen->buffers[1])
    reset_default_colours(screen, screen->buffers[1]);
}
