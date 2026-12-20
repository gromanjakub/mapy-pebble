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
static char s_eta[12];                  // arrival time, e.g. "21:28"
static int s_progress = -1;             // trip progress in percent, -1 = unknown
static bool s_show_eta;                 // bottom bar shows arrival instead of time left

#define PERSIST_SHOW_ETA 1
#define PERSIST_MAP_ZOOM 2
#define COMMAND_STOP_NAVIGATION 1
static uint8_t s_icon[ICON_BUF_SIZE];
static int s_icon_w, s_icon_h;

static char s_places_buf[PLACES_BUF];
static char *s_places[MAX_PLACES];
static int s_place_count;

static char s_time[8];
static AppTimer *s_retry_timer;

static bool s_phone_connected = true;   // Bluetooth link to the phone
static char s_status[40];               // short-lived message on the idle screen
static AppTimer *s_status_timer;
static bool s_navigate_pending;         // a NavigateTo message is in the outbox
static int s_navigate_queued = -1;      // place to request once the outbox is free
static time_t s_last_rx;                // when the phone last sent anything

// No update for this long while navigating: ask the phone whether we are still current.
#define STALE_CHECK_S 90
// ...and still nothing after this long: tell the user the instructions are frozen.
#define STALE_SHOW_S 150

// ---------------------------------------------------------------- messaging

static int prv_icon_size(GRect b) { return b.size.w >= 200 ? 96 : 64; }

static void prv_send_ready(void *ctx) {
  s_retry_timer = NULL;
  if (!s_phone_connected) return;  // prv_connection() restarts the handshake on reconnect
  // keep asking until the phone app answers (it may not be bound yet)
  if (!s_connected_once) s_retry_timer = app_timer_register(5000, prv_send_ready, NULL);
  DictionaryIterator *it;
  if (app_message_outbox_begin(&it) != APP_MSG_OK) return;
  dict_write_int32(it, MESSAGE_KEY_Ready, PROTOCOL_VERSION);
  dict_write_int32(it, MESSAGE_KEY_IconSize,
                   prv_icon_size(layer_get_bounds(window_get_root_layer(s_main_window))));
  app_message_outbox_send();
}

static void prv_status_clear(void *ctx) {
  s_status_timer = NULL;
  s_status[0] = '\0';
  if (s_canvas) layer_mark_dirty(s_canvas);
}

// Shows `text` on the idle screen for a few seconds.
static void prv_status(const char *text) {
  strncpy(s_status, text, sizeof(s_status) - 1);
  s_status[sizeof(s_status) - 1] = '\0';
  if (s_status_timer) app_timer_cancel(s_status_timer);
  s_status_timer = app_timer_register(8000, prv_status_clear, NULL);
  if (s_canvas) layer_mark_dirty(s_canvas);
}

static void prv_navigate_failed(void) {
  s_navigate_pending = false;
  s_navigate_queued = -1;
  prv_status("Phone not reachable");
  vibes_double_pulse();
}

static void prv_send_navigate(int index) {
  if (!s_phone_connected) { prv_navigate_failed(); return; }
  DictionaryIterator *it;
  AppMessageResult r = app_message_outbox_begin(&it);
  if (r == APP_MSG_BUSY) {
    // A handshake is still in flight; send as soon as its result comes back.
    s_navigate_queued = index;
    prv_status("Starting on phone...");
    return;
  }
  if (r != APP_MSG_OK) { prv_navigate_failed(); return; }
  dict_write_int32(it, MESSAGE_KEY_NavigateTo, index);
  if (app_message_outbox_send() != APP_MSG_OK) { prv_navigate_failed(); return; }
  s_navigate_queued = -1;
  s_navigate_pending = true;
  prv_status("Starting on phone...");
  vibes_short_pulse();
}

static void prv_send_queued_navigate(void) {
  if (s_navigate_queued < 0) return;
  int index = s_navigate_queued;
  s_navigate_queued = -1;
  prv_send_navigate(index);
}

static void prv_outbox_sent(DictionaryIterator *it, void *ctx) {
  s_navigate_pending = false;
  prv_send_queued_navigate();
}

static void prv_outbox_failed(DictionaryIterator *it, AppMessageResult reason, void *ctx) {
  // Handshake failures are retried by the timer; only a lost "navigate" needs telling.
  if (s_navigate_pending) { prv_navigate_failed(); return; }
  prv_send_queued_navigate();
}

static void prv_connection(bool connected) {
  s_phone_connected = connected;
  if (connected) {
    // Whatever we show may be out of date: ask the phone for everything again.
    s_connected_once = false;
    if (s_retry_timer) app_timer_cancel(s_retry_timer);
    s_retry_timer = app_timer_register(1000, prv_send_ready, NULL);
  }
  if (s_canvas) layer_mark_dirty(s_canvas);
}

static void prv_send_command(int command) {
  DictionaryIterator *it;
  if (!s_phone_connected || app_message_outbox_begin(&it) != APP_MSG_OK) {
    prv_status("Phone not reachable");
    vibes_double_pulse();
    return;
  }
  dict_write_int32(it, MESSAGE_KEY_Command, command);
  app_message_outbox_send();
  vibes_short_pulse();
}

// ------------------------------------------------------------------ map view
// The phone renders a static map of its position, reduces it to the watch's 64
// colours and sends it in chunks; rows appear as they arrive.
#ifdef PBL_COLOR
static Window *s_map_window;
static Layer *s_map_layer;
static GBitmap *s_map_bmp;
static int s_map_id;            // identifies the current request; stale chunks are ignored
static int s_map_got, s_map_total;
static int s_map_zoom = 15;
static char s_map_msg[64];
static AppTimer *s_map_timer;

static void prv_map_send(void *ctx) {
  s_map_timer = NULL;
  if (!s_map_layer) return;
  GRect b = layer_get_bounds(s_map_layer);
  DictionaryIterator *it;
  if (app_message_outbox_begin(&it) != APP_MSG_OK) {  // outbox busy: try again shortly
    s_map_timer = app_timer_register(400, prv_map_send, NULL);
    return;
  }
  dict_write_int32(it, MESSAGE_KEY_MapRequest, s_map_id);
  dict_write_int32(it, MESSAGE_KEY_MapW, b.size.w);
  dict_write_int32(it, MESSAGE_KEY_MapH, b.size.h);
  dict_write_int32(it, MESSAGE_KEY_MapZoom, s_map_zoom);
  app_message_outbox_send();
}

static void prv_map_request(void) {
  s_map_id++;
  s_map_got = 0;
  snprintf(s_map_msg, sizeof(s_map_msg),
           s_phone_connected ? "Loading map...\nzoom %d" : "Phone disconnected", s_map_zoom);
  if (s_map_timer) app_timer_cancel(s_map_timer);
  s_map_timer = NULL;
  if (s_phone_connected) prv_map_send(NULL);
  layer_mark_dirty(s_map_layer);
}

static void prv_map_inbox(DictionaryIterator *it, int id) {
  if (!s_map_bmp || id != s_map_id) return;
  Tuple *err = dict_find(it, MESSAGE_KEY_MapError);
  if (err) {
    strncpy(s_map_msg, err->value->cstring, sizeof(s_map_msg) - 1);
    s_map_msg[sizeof(s_map_msg) - 1] = '\0';
  }
  Tuple *off = dict_find(it, MESSAGE_KEY_MapOffset);
  Tuple *data = dict_find(it, MESSAGE_KEY_MapData);
  if (off && data) {
    GRect b = gbitmap_get_bounds(s_map_bmp);
    int w = b.size.w, stride = gbitmap_get_bytes_per_row(s_map_bmp);
    uint8_t *px = gbitmap_get_data(s_map_bmp);
    int o = off->value->int32;
    for (int i = 0; i < data->length && o >= 0 && o + i < s_map_total; i++)
      px[((o + i) / w) * stride + (o + i) % w] = data->value->data[i];
    s_map_got = o + data->length;
    s_map_msg[0] = '\0';
  }
  layer_mark_dirty(s_map_layer);
}

static void prv_map_draw(Layer *layer, GContext *ctx) {
  GRect b = layer_get_bounds(layer);
  if (s_map_bmp) graphics_draw_bitmap_in_rect(ctx, s_map_bmp, b);
  if (s_map_msg[0]) {
    GRect box = GRect(10, b.size.h / 2 - 34, b.size.w - 20, 68);
    graphics_context_set_fill_color(ctx, GColorBlack);
    graphics_fill_rect(ctx, box, 6, GCornersAll);
    graphics_context_set_text_color(ctx, GColorWhite);
    graphics_draw_text(ctx, s_map_msg, fonts_get_system_font(FONT_KEY_GOTHIC_18_BOLD),
                       GRect(box.origin.x + 4, box.origin.y + 6, box.size.w - 8, box.size.h - 8),
                       GTextOverflowModeTrailingEllipsis, GTextAlignmentCenter, NULL);
  } else if (s_map_got < s_map_total) {   // download progress
    graphics_context_set_fill_color(ctx, GColorBlack);
    graphics_fill_rect(ctx, GRect(0, b.size.h - 4, b.size.w, 4), 0, GCornerNone);
    graphics_context_set_fill_color(ctx, GColorGreen);
    graphics_fill_rect(ctx, GRect(0, b.size.h - 4, b.size.w * s_map_got / s_map_total, 4), 0, GCornerNone);
  }
}

static void prv_map_zoom(int delta) {
  int z = s_map_zoom + delta;
  if (z < 3 || z > 19) return;
  s_map_zoom = z;
  persist_write_int(PERSIST_MAP_ZOOM, z);
  // keep the old picture on screen until the new one starts arriving
  prv_map_request();
}
static void prv_map_up(ClickRecognizerRef r, void *ctx) { prv_map_zoom(1); }
static void prv_map_down(ClickRecognizerRef r, void *ctx) { prv_map_zoom(-1); }
static void prv_map_select(ClickRecognizerRef r, void *ctx) { prv_map_request(); }
static void prv_map_clicks(void *ctx) {
  window_single_click_subscribe(BUTTON_ID_UP, prv_map_up);
  window_single_click_subscribe(BUTTON_ID_DOWN, prv_map_down);
  window_single_click_subscribe(BUTTON_ID_SELECT, prv_map_select);
}

static void prv_map_load(Window *w) {
  Layer *root = window_get_root_layer(w);
  GRect b = layer_get_bounds(root);
  s_map_layer = layer_create(b);
  layer_set_update_proc(s_map_layer, prv_map_draw);
  layer_add_child(root, s_map_layer);
  s_map_total = b.size.w * b.size.h;
  s_map_bmp = gbitmap_create_blank(b.size, GBitmapFormat8Bit);
  if (s_map_bmp) {
    memset(gbitmap_get_data(s_map_bmp), GColorBlackARGB8, gbitmap_get_bytes_per_row(s_map_bmp) * b.size.h);
    prv_map_request();
  } else {
    strncpy(s_map_msg, "Not enough memory", sizeof(s_map_msg) - 1);
  }
}

static void prv_map_unload(Window *w) {
  if (s_map_timer) { app_timer_cancel(s_map_timer); s_map_timer = NULL; }
  s_map_id++;   // anything still on its way is for a window that is gone
  DictionaryIterator *it;   // tell the phone to stop sending (best effort)
  if (app_message_outbox_begin(&it) == APP_MSG_OK) {
    dict_write_int32(it, MESSAGE_KEY_MapRequest, 0);
    app_message_outbox_send();
  }
  if (s_map_bmp) { gbitmap_destroy(s_map_bmp); s_map_bmp = NULL; }
  layer_destroy(s_map_layer);
  s_map_layer = NULL;
}
#endif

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
  s_last_rx = time(NULL);
  if (s_retry_timer) { app_timer_cancel(s_retry_timer); s_retry_timer = NULL; }
  Tuple *t;
#ifdef PBL_COLOR
  if ((t = dict_find(it, MESSAGE_KEY_MapRequest))) { prv_map_inbox(it, t->value->int32); return; }
#endif
  if ((t = dict_find(it, MESSAGE_KEY_NavState))) {
    s_nav_active = t->value->int32 != 0;
    if (!s_nav_active) {
      s_distance[0] = s_instruction[0] = s_info[0] = s_eta[0] = '\0';
      s_icon_w = s_icon_h = 0;
      s_progress = -1;
    }
    if (s_places_menu) menu_layer_reload_data(s_places_menu);  // "Stop navigation" row
  }
  if ((t = dict_find(it, MESSAGE_KEY_Eta)))
    strncpy(s_eta, t->value->cstring, sizeof(s_eta) - 1);
  if ((t = dict_find(it, MESSAGE_KEY_Progress))) s_progress = t->value->int32;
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
    // strncpy zero-pads, so the buffer stays terminated and old names are wiped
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
  if (s_canvas) layer_mark_dirty(s_canvas);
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

// First font of `keys` in which `s` fits into `box`; the last one if none does.
static const char *prv_fit_font(const char *s, const char *const *keys, int count, GRect box) {
  for (int i = 0; i < count - 1; i++) {
    GSize size = graphics_text_layout_get_content_size(
        s, fonts_get_system_font(keys[i]), GRect(0, 0, box.size.w, 2000),
        GTextOverflowModeWordWrap, GTextAlignmentCenter);
    if (size.h <= box.size.h) return keys[i];
  }
  return keys[count - 1];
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
  // Instructions are frozen: no Bluetooth, or the phone app stopped answering.
  bool lost = s_nav_active &&
              (!s_phone_connected || time(NULL) - s_last_rx > STALE_SHOW_S);
  graphics_context_set_fill_color(ctx, lost ? PBL_IF_COLOR_ELSE(GColorRed, GColorWhite) : accent);
  graphics_fill_rect(ctx, bar, 0, GCornerNone);
  graphics_context_set_text_color(ctx, accent_text);
  const char *bar_font = big ? FONT_KEY_GOTHIC_24_BOLD : FONT_KEY_GOTHIC_18_BOLD;
  GRect bar_text = GRect(4, bar.origin.y - (big ? 5 : 4), b.size.w - 8, bar_h + 4);
  prv_text(ctx, s_time, bar_font, bar_text, GTextAlignmentRight);
  if (lost) {
    prv_text(ctx, "No phone", bar_font, bar_text, GTextAlignmentLeft);
  } else if (s_nav_active && (s_info[0] || s_eta[0])) {
    static char eta_text[24];
    snprintf(eta_text, sizeof(eta_text), "Arr. %s", s_eta);
    const char *s_left = (s_eta[0] && (s_show_eta || !s_info[0])) ? eta_text : s_info;
    int clock_w = graphics_text_layout_get_content_size(
        s_time, fonts_get_system_font(bar_font), bar_text,
        GTextOverflowModeTrailingEllipsis, GTextAlignmentRight).w;
    GRect info_r = bar_text;
    info_r.size.w -= clock_w + 8;
    // fall back to a smaller font when the trip summary does not fit beside the clock
    const char *small_font = big ? FONT_KEY_GOTHIC_18_BOLD : FONT_KEY_GOTHIC_14_BOLD;
    int need = graphics_text_layout_get_content_size(
        s_left, fonts_get_system_font(bar_font), GRect(0, 0, 500, bar_h + 4),
        GTextOverflowModeTrailingEllipsis, GTextAlignmentLeft).w;
    if (need > info_r.size.w) {
      info_r.origin.y += big ? 4 : 3;
      prv_text(ctx, s_left, small_font, info_r, GTextAlignmentLeft);
    } else {
      prv_text(ctx, s_left, bar_font, info_r, GTextAlignmentLeft);
    }
  }
  if (s_nav_active && s_progress > 0) {
    // trip progress: a thin line growing along the top edge of the bar
    int pw = b.size.w * (s_progress > 100 ? 100 : s_progress) / 100;
    graphics_context_set_fill_color(ctx, PBL_IF_COLOR_ELSE(GColorWhite, GColorBlack));
    graphics_fill_rect(ctx, GRect(0, bar.origin.y, pw, 2), 0, GCornerNone);
  }

  graphics_context_set_text_color(ctx, GColorWhite);
  if (!s_nav_active) {
    int y = b.size.h / 2 - (big ? 70 : 56);
    graphics_context_set_text_color(ctx, PBL_IF_COLOR_ELSE(GColorGreen, GColorWhite));
    prv_text(ctx, "Mapy", big ? FONT_KEY_BITHAM_42_BOLD : FONT_KEY_BITHAM_30_BLACK,
             GRect(0, y, b.size.w, 50), GTextAlignmentCenter);
    graphics_context_set_text_color(ctx, GColorWhite);
    const char *line = !s_phone_connected ? "Phone disconnected"
                     : s_status[0] ? s_status
                     : s_connected_once ? "No active navigation" : "Waiting for phone...";
    prv_text(ctx, line,
             big ? FONT_KEY_GOTHIC_24_BOLD : FONT_KEY_GOTHIC_18_BOLD,
             GRect(4, y + (big ? 52 : 40), b.size.w - 8, 56), GTextAlignmentCenter);
    prv_text(ctx, PBL_IF_COLOR_ELSE("UP map   SELECT places", "SELECT: places"), big ? FONT_KEY_GOTHIC_18 : FONT_KEY_GOTHIC_14,
             GRect(4, y + (big ? 108 : 86), b.size.w - 8, 24), GTextAlignmentCenter);
    return;
  }

  int y = 2;
  if (s_icon_w > 0) {
    // The arrow is centred in a fixed box so the text below does not jump
    // between maneuvers with differently shaped arrows.
    int box = prv_icon_size(b);
    if (box < s_icon_h) box = s_icon_h;
    prv_draw_icon(ctx, GPoint((b.size.w - s_icon_w) / 2, y + (box - s_icon_h) / 2), GColorWhite);
    y += box;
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
    // Long street names step down to a font in which they wrap instead of being cut.
    static const char *const big_fonts[] = {
      FONT_KEY_GOTHIC_28_BOLD, FONT_KEY_GOTHIC_24_BOLD, FONT_KEY_GOTHIC_18_BOLD };
    static const char *const small_fonts[] = {
      FONT_KEY_GOTHIC_24_BOLD, FONT_KEY_GOTHIC_18_BOLD, FONT_KEY_GOTHIC_14_BOLD };
    GRect box = GRect(4, y - 4, b.size.w - 8, remaining + 2);
    prv_text(ctx, s_instruction, prv_fit_font(s_instruction, big ? big_fonts : small_fonts, 3, box),
             box, GTextAlignmentCenter);
  }
}

// ------------------------------------------------------------- places menu

// While navigating, the first row stops the navigation; the places follow.
static uint16_t prv_menu_rows(MenuLayer *m, uint16_t section, void *ctx) {
  return (s_nav_active ? 1 : 0) + (s_place_count ? s_place_count : 1);
}

static void prv_menu_draw(GContext *ctx, const Layer *cell, MenuIndex *idx, void *c) {
  int row = idx->row - (s_nav_active ? 1 : 0);
  if (row < 0)
    menu_cell_basic_draw(ctx, cell, "Stop navigation", NULL, NULL);
  else if (!s_place_count)
    menu_cell_basic_draw(ctx, cell, "No places", "Add them in the phone app", NULL);
  else if (row < s_place_count)
    menu_cell_basic_draw(ctx, cell, s_places[row], NULL, NULL);
}

static void prv_menu_select(MenuLayer *m, MenuIndex *idx, void *ctx) {
  int row = idx->row - (s_nav_active ? 1 : 0);
  if (row < 0) {
    prv_send_command(COMMAND_STOP_NAVIGATION);
  } else {
    if (!s_place_count || row >= s_place_count) return;
    prv_send_navigate(row);
  }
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

static void prv_up(ClickRecognizerRef r, void *ctx) {
#ifdef PBL_COLOR
  window_stack_push(s_map_window, true);
#else
  prv_refresh(r, ctx);
#endif
}

// DOWN switches the bottom bar between time/distance left and the arrival time.
static void prv_down(ClickRecognizerRef r, void *ctx) {
  s_show_eta = !s_show_eta;
  persist_write_bool(PERSIST_SHOW_ETA, s_show_eta);
  if (s_canvas) layer_mark_dirty(s_canvas);
}

static void prv_clicks(void *ctx) {
  window_single_click_subscribe(BUTTON_ID_SELECT, prv_select);
  window_long_click_subscribe(BUTTON_ID_SELECT, 0, prv_refresh, NULL);
  window_single_click_subscribe(BUTTON_ID_UP, prv_up);
  window_single_click_subscribe(BUTTON_ID_DOWN, prv_down);
}

static void prv_tick(struct tm *t, TimeUnits units) {
  strftime(s_time, sizeof(s_time), clock_is_24h_style() ? "%H:%M" : "%I:%M", t);
  // Heartbeat: the phone only talks when something changes, so a long silence during
  // navigation is either a quiet road or a dead link. Asking again tells them apart.
  if (s_nav_active && s_phone_connected && !s_retry_timer &&
      time(NULL) - s_last_rx > STALE_CHECK_S) {
    s_connected_once = false;   // makes prv_send_ready() retry until answered
    prv_send_ready(NULL);
  }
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

#ifdef PBL_COLOR
  s_map_window = window_create();
  window_set_background_color(s_map_window, GColorBlack);
  window_set_click_config_provider(s_map_window, prv_map_clicks);
  window_set_window_handlers(s_map_window, (WindowHandlers){
    .load = prv_map_load, .unload = prv_map_unload });
  if (persist_exists(PERSIST_MAP_ZOOM)) s_map_zoom = persist_read_int(PERSIST_MAP_ZOOM);
#endif
  s_show_eta = persist_read_bool(PERSIST_SHOW_ETA);

  time_t now = time(NULL);
  prv_tick(localtime(&now), MINUTE_UNIT);
  tick_timer_service_subscribe(MINUTE_UNIT, prv_tick);

  app_message_register_inbox_received(prv_inbox);
  app_message_register_outbox_sent(prv_outbox_sent);
  app_message_register_outbox_failed(prv_outbox_failed);
  // Largest message: a 96x96 icon (1152 bytes) plus every text field and the places list.
  uint32_t inbox = app_message_inbox_size_maximum();
  app_message_open(inbox < 2048 ? inbox : 2048, 64);

  s_phone_connected = connection_service_peek_pebble_app_connection();
  connection_service_subscribe((ConnectionHandlers){ .pebble_app_connection_handler = prv_connection });

  window_stack_push(s_main_window, true);
  prv_send_ready(NULL);
}

static void prv_deinit(void) {
#ifdef PBL_COLOR
  window_destroy(s_map_window);
#endif
  window_destroy(s_places_window);
  window_destroy(s_main_window);
}

int main(void) {
  prv_init();
  app_event_loop();
  prv_deinit();
}
