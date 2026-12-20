// Mapy for Pebble - shows turn-by-turn instructions relayed by the Android
// companion app (which reads the Mapy.com navigation notification).
#include <pebble.h>

#define PROTOCOL_VERSION 1
#define MAX_ICON 96
#define ICON_BUF_SIZE (MAX_ICON * ((MAX_ICON + 7) / 8))
#define MAX_PLACES 12
#define PLACES_BUF 400

static Window *s_main_window;
static Layer *s_canvas;
static Window *s_places_window;
static MenuLayer *s_places_menu;

static bool s_nav_active;
static bool s_connected_once;   // phone answered at least once
static char s_distance[24];
static char s_instruction[96];
static char s_info[48];
static uint8_t s_icon[ICON_BUF_SIZE];
static int s_icon_w, s_icon_h;

static char s_places_buf[PLACES_BUF];
static char *s_places[MAX_PLACES];
static int s_place_count;

static char s_time[8];
static AppTimer *s_retry_timer;

// ---------------------------------------------------------------- messaging

static int prv_icon_size(GRect b) { return b.size.w >= 200 ? 96 : 64; }

static void prv_send_ready(void *ctx) {
  s_retry_timer = NULL;
  // keep asking until the phone app answers (it may not be bound yet)
  if (!s_connected_once) s_retry_timer = app_timer_register(5000, prv_send_ready, NULL);
  DictionaryIterator *it;
  if (app_message_outbox_begin(&it) != APP_MSG_OK) return;
  dict_write_int32(it, MESSAGE_KEY_Ready, PROTOCOL_VERSION);
  dict_write_int32(it, MESSAGE_KEY_IconSize,
                   prv_icon_size(layer_get_bounds(window_get_root_layer(s_main_window))));
  app_message_outbox_send();
}

static void prv_send_navigate(int index) {
  DictionaryIterator *it;
  if (app_message_outbox_begin(&it) != APP_MSG_OK) return;
  dict_write_int32(it, MESSAGE_KEY_NavigateTo, index);
  app_message_outbox_send();
}

static void prv_parse_places(void) {
  s_place_count = 0;
  char *p = s_places_buf;
  while (*p && s_place_count < MAX_PLACES) {
    s_places[s_place_count++] = p;
    char *nl = strchr(p, '\n');
    if (!nl) break;
    *nl = '\0';
    p = nl + 1;
  }
  if (s_places_menu) menu_layer_reload_data(s_places_menu);
}

static void prv_inbox(DictionaryIterator *it, void *ctx) {
  s_connected_once = true;
  if (s_retry_timer) { app_timer_cancel(s_retry_timer); s_retry_timer = NULL; }
  Tuple *t;
  if ((t = dict_find(it, MESSAGE_KEY_NavState))) {
    s_nav_active = t->value->int32 != 0;
    if (!s_nav_active) {
      s_distance[0] = s_instruction[0] = s_info[0] = '\0';
      s_icon_w = s_icon_h = 0;
    }
  }
  if ((t = dict_find(it, MESSAGE_KEY_Distance)))
    strncpy(s_distance, t->value->cstring, sizeof(s_distance) - 1);
  if ((t = dict_find(it, MESSAGE_KEY_Instruction)))
    strncpy(s_instruction, t->value->cstring, sizeof(s_instruction) - 1);
  if ((t = dict_find(it, MESSAGE_KEY_Info)))
    strncpy(s_info, t->value->cstring, sizeof(s_info) - 1);

  Tuple *tw = dict_find(it, MESSAGE_KEY_IconW);
  Tuple *th = dict_find(it, MESSAGE_KEY_IconH);
  Tuple *td = dict_find(it, MESSAGE_KEY_IconData);
  if (tw && th) {
    int w = tw->value->int32, h = th->value->int32;
    int need = h * ((w + 7) / 8);
    if (td && w > 0 && h > 0 && w <= MAX_ICON && h <= MAX_ICON && td->length >= need) {
      memcpy(s_icon, td->value->data, need);
      s_icon_w = w;
      s_icon_h = h;
    } else {
      s_icon_w = s_icon_h = 0;  // w=0 clears the icon
    }
  }
  if ((t = dict_find(it, MESSAGE_KEY_Places))) {
    strncpy(s_places_buf, t->value->cstring, sizeof(s_places_buf) - 1);
    prv_parse_places();
  }
  if ((t = dict_find(it, MESSAGE_KEY_Vibe))) {
    int v = t->value->int32;
    if (v == 1) vibes_short_pulse();
    else if (v == 2) vibes_double_pulse();
    else if (v == 3) vibes_long_pulse();
    if (v) light_enable_interaction();
  }
  layer_mark_dirty(s_canvas);
}

// ------------------------------------------------------------------ drawing

static void prv_draw_icon(GContext *ctx, GPoint origin, GColor color) {
  graphics_context_set_stroke_color(ctx, color);
  graphics_context_set_stroke_width(ctx, 1);
  int stride = (s_icon_w + 7) / 8;
  for (int y = 0; y < s_icon_h; y++) {
    const uint8_t *row = s_icon + y * stride;
    int x = 0;
    while (x < s_icon_w) {
      while (x < s_icon_w && !(row[x >> 3] & (0x80 >> (x & 7)))) x++;
      int start = x;
      while (x < s_icon_w && (row[x >> 3] & (0x80 >> (x & 7)))) x++;
      if (x > start)
        graphics_draw_line(ctx, GPoint(origin.x + start, origin.y + y),
                           GPoint(origin.x + x - 1, origin.y + y));
    }
  }
}

static void prv_text(GContext *ctx, const char *s, const char *font_key, GRect r,
                     GTextAlignment align) {
  graphics_draw_text(ctx, s, fonts_get_system_font(font_key), r,
                     GTextOverflowModeTrailingEllipsis, align, NULL);
}

static void prv_canvas_update(Layer *layer, GContext *ctx) {
  GRect b = layer_get_bounds(layer);
  bool big = b.size.w >= 200;
  GColor accent = PBL_IF_COLOR_ELSE(GColorIslamicGreen, GColorWhite);
  GColor accent_text = PBL_IF_COLOR_ELSE(GColorWhite, GColorBlack);
  graphics_context_set_fill_color(ctx, GColorBlack);
  graphics_fill_rect(ctx, b, 0, GCornerNone);

  int bar_h = big ? 26 : 20;
  // bottom bar: info on the left, clock on the right
  GRect bar = GRect(0, b.size.h - bar_h, b.size.w, bar_h);
  graphics_context_set_fill_color(ctx, accent);
  graphics_fill_rect(ctx, bar, 0, GCornerNone);
  graphics_context_set_text_color(ctx, accent_text);
  const char *bar_font = big ? FONT_KEY_GOTHIC_24_BOLD : FONT_KEY_GOTHIC_18_BOLD;
  GRect bar_text = GRect(4, bar.origin.y - (big ? 5 : 4), b.size.w - 8, bar_h + 4);
  prv_text(ctx, s_time, bar_font, bar_text, GTextAlignmentRight);
  if (s_nav_active && s_info[0]) {
    int clock_w = graphics_text_layout_get_content_size(
        s_time, fonts_get_system_font(bar_font), bar_text,
        GTextOverflowModeTrailingEllipsis, GTextAlignmentRight).w;
    GRect info_r = bar_text;
    info_r.size.w -= clock_w + 8;
    // fall back to a smaller font when the trip summary does not fit beside the clock
    const char *small_font = big ? FONT_KEY_GOTHIC_18_BOLD : FONT_KEY_GOTHIC_14_BOLD;
    int need = graphics_text_layout_get_content_size(
        s_info, fonts_get_system_font(bar_font), GRect(0, 0, 500, bar_h + 4),
        GTextOverflowModeTrailingEllipsis, GTextAlignmentLeft).w;
    if (need > info_r.size.w) {
      info_r.origin.y += big ? 4 : 3;
      prv_text(ctx, s_info, small_font, info_r, GTextAlignmentLeft);
    } else {
      prv_text(ctx, s_info, bar_font, info_r, GTextAlignmentLeft);
    }
  }

  graphics_context_set_text_color(ctx, GColorWhite);
  if (!s_nav_active) {
    int y = b.size.h / 2 - (big ? 70 : 56);
    graphics_context_set_text_color(ctx, PBL_IF_COLOR_ELSE(GColorGreen, GColorWhite));
    prv_text(ctx, "Mapy", big ? FONT_KEY_BITHAM_42_BOLD : FONT_KEY_BITHAM_30_BLACK,
             GRect(0, y, b.size.w, 50), GTextAlignmentCenter);
    graphics_context_set_text_color(ctx, GColorWhite);
    prv_text(ctx, s_connected_once ? "No active navigation" : "Waiting for phone...",
             big ? FONT_KEY_GOTHIC_24_BOLD : FONT_KEY_GOTHIC_18_BOLD,
             GRect(4, y + (big ? 52 : 40), b.size.w - 8, 56), GTextAlignmentCenter);
    prv_text(ctx, "SELECT: places", big ? FONT_KEY_GOTHIC_18 : FONT_KEY_GOTHIC_14,
             GRect(4, y + (big ? 108 : 86), b.size.w - 8, 24), GTextAlignmentCenter);
    return;
  }

  int y = 2;
  bool has_icon = s_icon_w > 0;
  if (has_icon) {
    prv_draw_icon(ctx, GPoint((b.size.w - s_icon_w) / 2, y), GColorWhite);
    y += s_icon_h;
  }
  if (s_distance[0]) {
    int dh = big ? 46 : 34;
    graphics_context_set_text_color(ctx, PBL_IF_COLOR_ELSE(GColorGreen, GColorWhite));
    prv_text(ctx, s_distance, big ? FONT_KEY_BITHAM_42_BOLD : FONT_KEY_BITHAM_30_BLACK,
             GRect(0, y - (big ? 6 : 4), b.size.w, dh + 6), GTextAlignmentCenter);
    y += dh;
  }
  graphics_context_set_text_color(ctx, GColorWhite);
  int remaining = b.size.h - bar_h - y;
  if (s_instruction[0] && remaining > 16) {
    const char *font = big ? FONT_KEY_GOTHIC_28_BOLD : FONT_KEY_GOTHIC_24_BOLD;
    prv_text(ctx, s_instruction, font, GRect(4, y - 4, b.size.w - 8, remaining),
             GTextAlignmentCenter);
  }
}

// ------------------------------------------------------------- places menu

static uint16_t prv_menu_rows(MenuLayer *m, uint16_t section, void *ctx) {
  return s_place_count ? s_place_count : 1;
}

static void prv_menu_draw(GContext *ctx, const Layer *cell, MenuIndex *idx, void *c) {
  if (!s_place_count)
    menu_cell_basic_draw(ctx, cell, "No places", "Add them in the phone app", NULL);
  else
    menu_cell_basic_draw(ctx, cell, s_places[idx->row], NULL, NULL);
}

static void prv_menu_select(MenuLayer *m, MenuIndex *idx, void *ctx) {
  if (!s_place_count) return;
  prv_send_navigate(idx->row);
  vibes_short_pulse();
  window_stack_pop(true);
}

static void prv_places_load(Window *w) {
  Layer *root = window_get_root_layer(w);
  s_places_menu = menu_layer_create(layer_get_bounds(root));
  menu_layer_set_callbacks(s_places_menu, NULL, (MenuLayerCallbacks){
    .get_num_rows = prv_menu_rows,
    .draw_row = prv_menu_draw,
    .select_click = prv_menu_select,
  });
#ifdef PBL_COLOR
  menu_layer_set_highlight_colors(s_places_menu, GColorIslamicGreen, GColorWhite);
#endif
  menu_layer_set_click_config_onto_window(s_places_menu, w);
  layer_add_child(root, menu_layer_get_layer(s_places_menu));
}

static void prv_places_unload(Window *w) {
  menu_layer_destroy(s_places_menu);
  s_places_menu = NULL;
}

// --------------------------------------------------------------- main window

static void prv_select(ClickRecognizerRef r, void *ctx) {
  window_stack_push(s_places_window, true);
}

static void prv_refresh(ClickRecognizerRef r, void *ctx) {
  if (s_retry_timer) app_timer_cancel(s_retry_timer);
  prv_send_ready(NULL);
}

static void prv_clicks(void *ctx) {
  window_single_click_subscribe(BUTTON_ID_SELECT, prv_select);
  window_single_click_subscribe(BUTTON_ID_UP, prv_refresh);
  window_single_click_subscribe(BUTTON_ID_DOWN, prv_refresh);
}

static void prv_tick(struct tm *t, TimeUnits units) {
  strftime(s_time, sizeof(s_time), clock_is_24h_style() ? "%H:%M" : "%I:%M", t);
  if (s_canvas) layer_mark_dirty(s_canvas);
}

static void prv_main_load(Window *w) {
  Layer *root = window_get_root_layer(w);
  s_canvas = layer_create(layer_get_bounds(root));
  layer_set_update_proc(s_canvas, prv_canvas_update);
  layer_add_child(root, s_canvas);
}

static void prv_main_unload(Window *w) { layer_destroy(s_canvas); s_canvas = NULL; }

static void prv_init(void) {
  s_main_window = window_create();
  window_set_background_color(s_main_window, GColorBlack);
  window_set_click_config_provider(s_main_window, prv_clicks);
  window_set_window_handlers(s_main_window, (WindowHandlers){
    .load = prv_main_load, .unload = prv_main_unload });
  s_places_window = window_create();
  window_set_window_handlers(s_places_window, (WindowHandlers){
    .load = prv_places_load, .unload = prv_places_unload });

  time_t now = time(NULL);
  prv_tick(localtime(&now), MINUTE_UNIT);
  tick_timer_service_subscribe(MINUTE_UNIT, prv_tick);

  app_message_register_inbox_received(prv_inbox);
  app_message_open(2048, 64);

  window_stack_push(s_main_window, true);
  prv_send_ready(NULL);
}

static void prv_deinit(void) {
  window_destroy(s_places_window);
  window_destroy(s_main_window);
}

int main(void) {
  prv_init();
  app_event_loop();
  prv_deinit();
}
