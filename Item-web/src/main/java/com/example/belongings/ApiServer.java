package main.java.com.example.belongings;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Webサーバー本体。JDK標準の HttpServer を使っているので、追加ライブラリは不要。
 * 画面(HTML/CSS/JS)は src/main/resources/static の静的ファイルをそのまま返し、
 * データのやり取りは /api/... のJSON APIで行う(ブラウザ側の script.js が fetch() で呼び出す)。
 *
 * APIの一覧:
 * GET /api/items 一覧取得 (?category=家電 で絞り込み、?includeDisposed=true で手放し済み含む)
 * GET /api/items/{id} 1件取得
 * POST /api/items 追加
 * PUT /api/items/{id} 更新
 * POST /api/items/{id}/dispose 手放した日を今日にする(一覧から隠れる)
 * POST /api/items/{id}/restore 手放した状態を取り消す(一覧に戻す)
 * DELETE /api/items/{id} 削除
 * GET /api/meta カテゴリ一覧・購入店舗/保管場所の候補・設定値(警告日数)
 */
public class ApiServer {

  private final Config cfg;
  private final ItemRepository repo;
  private final HttpServer server;
  private final Path staticDir; // HTML/CSS/JS を置いているフォルダ
  private static final String DUPLICATE_ID = "ID番号が重複しています"; // IDの編集用に追加

  /** URLの中の {id} 部分を取り出すための正規表現。例: /api/items/12/dispose */
  private static final Pattern ITEM_PATH =
      Pattern.compile("^/api/items/(\\d+)(?:/(dispose|restore))?$");

  public ApiServer(Config cfg, ItemRepository repo, Path staticDir) throws IOException {
    this.cfg = cfg;
    this.repo = repo;
    this.staticDir = staticDir;
    this.server = HttpServer.create(new InetSocketAddress(cfg.host, cfg.port), 0);
    this.server.createContext("/", this::handle);
    this.server.setExecutor(Executors.newFixedThreadPool(4));
  }

  public void start() {
    server.start();
  }

  // =====================================================================
  // リクエストの振り分け
  // =====================================================================

  private void handle(HttpExchange ex) throws IOException {
    try {
      String path = ex.getRequestURI().getPath();
      String method = ex.getRequestMethod();

      if (path.equals("/api/items") && method.equals("GET")) {
        listItems(ex);
      } else if (path.equals("/api/items") && method.equals("POST")) {
        createItem(ex);
      } else if (path.equals("/api/meta") && method.equals("GET")) {
        sendMeta(ex);
      } else if (path.equals("/api/locations") && method.equals("GET")) {
        sendLocations(ex);
      } else if (path.equals("/api/locations") && method.equals("PUT")) {
        saveLocations(ex);
      } else if (path.startsWith("/api/items/")) {
        handleItemPath(ex, path, method);
      } else if (path.startsWith("/api/")) {
        sendJson(ex, 404, "{\"error\":" + Json.str("APIが見つかりません") + "}");
      } else {
        serveStatic(ex, path); // それ以外は静的ファイル(HTML/CSS/JS)を返す
      }
    } catch (SQLException e) {
      e.printStackTrace();
      sendJson(ex, 500, "{\"error\":" + Json.str("DBエラー: " + e.getMessage()) + "}");
    } catch (Exception e) {
      e.printStackTrace();
      sendJson(ex, 500, "{\"error\":" + Json.str("エラー: " + e.getMessage()) + "}");
    } finally {
      ex.close();
    }
  }

  /** /api/items/{id} 、/api/items/{id}/dispose 、/api/items/{id}/restore の振り分け */
  private void handleItemPath(HttpExchange ex, String path, String method)
      throws IOException, SQLException {
    Matcher m = ITEM_PATH.matcher(path);
    if (!m.matches()) {
      sendJson(ex, 404, "{\"error\":" + Json.str("APIが見つかりません") + "}");
      return;
    }
    int id = Integer.parseInt(m.group(1));
    String action = m.group(2); // "dispose" / "restore" / null

    if (action == null && method.equals("GET")) {
      getItem(ex, id);
    } else if (action == null && method.equals("PUT")) {
      updateItem(ex, id);
    } else if (action == null && method.equals("DELETE")) {
      deleteItem(ex, id);
    } else if ("dispose".equals(action) && method.equals("POST")) {
      disposeItem(ex, id);
    } else if ("restore".equals(action) && method.equals("POST")) {
      restoreItem(ex, id);
    } else {
      sendJson(ex, 404, "{\"error\":" + Json.str("APIが見つかりません") + "}");
    }
  }

  // =====================================================================
  // 各APIの処理
  // =====================================================================

  /** GET /api/items : 一覧をJSON配列で返す */
  private void listItems(HttpExchange ex) throws SQLException, IOException {
    Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
    String category = query.get("category");
    if (category != null && category.isEmpty()) {
      category = null;
    }
    boolean includeDisposed = "true".equals(query.get("includeDisposed"));

    List<Item> items = repo.findAll(category, includeDisposed);
    StringBuilder b = new StringBuilder("[");
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        b.append(",");
      }
      b.append(toJson(items.get(i)));
    }
    b.append("]");
    sendJson(ex, 200, b.toString());
  }

  /** GET /api/items/{id} : 1件をJSONで返す */
  private void getItem(HttpExchange ex, int id) throws SQLException, IOException {
    Item item = repo.findById(id);
    if (item == null) {
      sendJson(ex, 404, "{\"error\":" + Json.str("所持品が見つかりません") + "}");
      return;
    }
    sendJson(ex, 200, toJson(item));
  }

  /** POST /api/items : 追加。成功したら作成後の一覧を返す */
  private void createItem(HttpExchange ex) throws SQLException, IOException {

    Map<String, String> body = Json.parseFlatObject(readBody(ex));

    ValidationResult r = parseAndValidate(body, 0);

    if (!r.errors.isEmpty()) {
      sendJson(ex, 400, errorsJson(r.errors));
      return;
    }

    // repo.insert(r.item);
    // 上記の1行を、以下に差し替え

    if (r.requestedId != null) {

      // ID番号を指定された場合: 重複していなければ、そのIDで登録する
      if (repo.findById(r.requestedId) != null) {
        sendJson(ex, 400, errorsJson(java.util.List.of(DUPLICATE_ID)));
        return;
      }

      r = parseAndValidate(body, r.requestedId); // IDを入れた状態の Item を作り直す
      repo.insertWithId(r.item);

    } else {
      repo.insert(r.item); // 空欄なら、これまでどおり自動でIDを振る
    }

    sendJson(ex, 200, "{\"ok\":true}");
  }

  /** PUT /api/items/{id} : 更新 */
  private void updateItem(HttpExchange ex, int id) throws SQLException, IOException {

    Map<String, String> body = Json.parseFlatObject(readBody(ex));
    ValidationResult r = parseAndValidate(body, id);

    if (!r.errors.isEmpty()) {
      sendJson(ex, 400, errorsJson(r.errors));
      return;
    }

    if (r.requestedId != null && r.requestedId != id) {
      // ID番号を変更された場合: 重複していなければ、先にIDだけ付け替える
      int newId = r.requestedId;
      if (repo.findById(newId) != null) {
        sendJson(ex, 400, errorsJson(java.util.List.of(DUPLICATE_ID)));
        return;
      }
      if (repo.changeId(id, newId) == 0) {
        sendJson(ex, 404, "{\"error\":" + Json.str("更新対象が見つかりませんでした") + "}");
        return;
      }
      r = parseAndValidate(body, newId); // 新しいIDを入れた状態の Item を作り直す
    }

    int n = repo.update(r.item);

    if (n == 0) {
      sendJson(ex, 404, "{\"error\":" + Json.str("更新対象が見つかりませんでした") + "}");
      return;
    }

    sendJson(ex, 200, "{\"ok\":true}");
  }

  /** DELETE /api/items/{id} : 削除 */
  private void deleteItem(HttpExchange ex, int id) throws SQLException, IOException {
    int n = repo.delete(id);
    sendJson(ex, n > 0 ? 200 : 404,
        n > 0 ? "{\"ok\":true}" : "{\"error\":" + Json.str("削除対象が見つかりませんでした") + "}");
  }

  /** POST /api/items/{id}/dispose : 「手放した日」を今日にする → 一覧から隠れる */
  private void disposeItem(HttpExchange ex, int id) throws SQLException, IOException {
    int n = repo.markDisposed(id);
    sendJson(ex, n > 0 ? 200 : 404,
        n > 0 ? "{\"ok\":true}" : "{\"error\":" + Json.str("対象が見つかりませんでした") + "}");
  }

  /** POST /api/items/{id}/restore : 手放した状態を取り消す(一覧に戻す) */
  private void restoreItem(HttpExchange ex, int id) throws SQLException, IOException {
    int n = repo.unmarkDisposed(id);
    sendJson(ex, n > 0 ? 200 : 404,
        n > 0 ? "{\"ok\":true}" : "{\"error\":" + Json.str("対象が見つかりませんでした") + "}");
  }

  /**
   * 保管場所を「玄関に近い順」に並べて返す。
   * 保存済みの並び順 → 設定ファイルの候補 → 所持品で使われている場所、の順に重複なしでまとめる
   * (新しく入力された場所は、いったん末尾に付く)。
   */
  private List<String> orderedLocations() throws SQLException {
    java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>(repo.findLocationOrder());
    set.addAll(cfg.locationPresets);
    set.addAll(repo.distinctLocations());
    return new java.util.ArrayList<>(set);
  }

  /** GET /api/locations : 並び順つきの保管場所一覧 */
  private void sendLocations(HttpExchange ex) throws SQLException, IOException {
    StringBuilder b = new StringBuilder("{\"locations\":[");
    List<String> list = orderedLocations();
    for (int i = 0; i < list.size(); i++) {
      if (i > 0)
        b.append(",");
      b.append(Json.str(list.get(i)));
    }
    b.append("]}");
    sendJson(ex, 200, b.toString());
  }

  /** PUT /api/locations : 並び順を保存。{"order":"玄関\n廊下\nリビング"} のように改行区切りで受け取る */
  private void saveLocations(HttpExchange ex) throws SQLException, IOException {
    Map<String, String> body = Json.parseFlatObject(readBody(ex));
    java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
    for (String s : trimOrEmpty(body.get("order")).split("\n")) {
      if (!s.trim().isEmpty()) {
        names.add(s.trim());
      }
    }
    repo.saveLocationOrder(new java.util.ArrayList<>(names));
    sendJson(ex, 200, "{\"ok\":true}");
  }

  /** GET /api/meta : カテゴリ一覧、購入店舗の候補、警告日数を返す(画面の初期化に使う) */
  private void sendMeta(HttpExchange ex) throws SQLException, IOException {
    StringBuilder b = new StringBuilder("{");
    b.append("\"categories\":[");
    for (int i = 0; i < cfg.categories.size(); i++) {
      if (i > 0)
        b.append(",");
      b.append(Json.str(cfg.categories.get(i)));
    }
    b.append("],\"stores\":[");
    // あらかじめ決めたリスト(config.properties の store.presets)を先に、
    // 実際にDBで使われている店名のうち、まだ無いものを後ろに足す(重複は除く)
    List<String> stores = new java.util.ArrayList<>(cfg.storePresets);
    for (String s : repo.distinctStores()) {
      if (!stores.contains(s)) {
        stores.add(s);
      }
    }
    for (int i = 0; i < stores.size(); i++) {
      if (i > 0)
        b.append(",");
      b.append(Json.str(stores.get(i)));
    }
    b.append("],\"locations\":[");

    // 削除
    // List<String> locations = new java.util.ArrayList<>(cfg.locationPresets);
    // for (String s : repo.distinctLocations()) {
    // if (!locations.contains(s)) {
    // locations.add(s);
    // }
    // }

    // 追加
    List<String> locations = orderedLocations();

    for (int i = 0; i < locations.size(); i++) {
      if (i > 0)
        b.append(",");
      b.append(Json.str(locations.get(i)));
    }
    b.append("],\"warningDays\":").append(cfg.warningDays);
    b.append("}");
    sendJson(ex, 200, b.toString());
  }

  // =====================================================================
  // 入力チェック(サーバー側でも必ず検証する。ブラウザ側の入力チェックだけに頼らない)
  // =====================================================================

  private static class ValidationResult {
    Item item;
    Integer requestedId; // ← 追加: フォームで入力されたID番号(空欄なら null)
    java.util.List<String> errors = new java.util.ArrayList<>();
  }

  private ValidationResult parseAndValidate(Map<String, String> f, int id) {
    ValidationResult r = new ValidationResult();

    String name = trimOrEmpty(f.get("name"));
    if (name.isEmpty()) {
      r.errors.add("名前を入力してください。");
    }

    // 変更前
    // String category = trimOrEmpty(f.get("category"));
    // if (category.isEmpty()) {
    // r.errors.add("カテゴリを選んでください。");
    // }

    // 変更後
    String category = trimOrEmpty(f.get("category"));
    if (category.isEmpty()) {
      category = "未分類"; // 未選択なら「未分類」として保存する
    }

    // 購入日・保証期限は任意(未入力なら null のまま保存する)
    LocalDate purchase = parseOptionalDate("購入日", f.get("purchase"), r.errors);
    LocalDate warranty = parseOptionalDate("保証期限", f.get("warranty"), r.errors);
    LocalDate disposal = parseOptionalDate("手放した日", f.get("disposal"), r.errors); // ←
                                                                                  // 「使い切った日」を編集するために、後に追加
    int price = 0;

    // ID番号(任意): 空欄なら null。入力があれば1以上の整数かを確認する
    String idText = trimOrEmpty(f.get("id"));
    if (!idText.isEmpty()) {
      try {
        int v = Integer.parseInt(idText);
        if (v < 1) {
          r.errors.add("ID番号は1以上の半角の整数で入力してください。");
        } else {
          r.requestedId = v;
        }
      } catch (NumberFormatException e) {
        r.errors.add("ID番号は1以上の半角の整数で入力してください。");
      }
    }

    String priceText = trimOrEmpty(f.get("price"));
    if (!priceText.isEmpty()) {
      try {
        price = Integer.parseInt(priceText);
        if (price < 0) {
          r.errors.add("値段は0以上で入力してください。");
        }
      } catch (NumberFormatException e) {
        r.errors.add("値段は半角の整数で入力してください。");
      }
    }

    r.item = new Item(id, name, category, trimOrEmpty(f.get("location")), purchase, price,
        trimOrEmpty(f.get("store")), warranty, trimOrEmpty(f.get("note")), disposal);
    return r;
  }

  /** 日付の入力チェック。空欄なら null を返し、エラーにはしない(購入日・保証期限などの任意項目用)。 */
  private LocalDate parseOptionalDate(String label, String text, List<String> errors) {
    String trimmed = trimOrEmpty(text);
    if (trimmed.isEmpty()) {
      return null;
    }
    try {
      return LocalDate.parse(trimmed);
    } catch (DateTimeParseException e) {
      errors.add(label + "を正しい日付(例: 2026-09-30)で入力してください。");
      return null;
    }
  }

  private String trimOrEmpty(String s) {
    return s == null ? "" : s.trim();
  }

  // =====================================================================
  // JSON変換・通信の補助
  // =====================================================================

  /** Item 1件をJSONオブジェクトの文字列に変換する */
  private String toJson(Item it) {
    Long days = it.daysUntilWarranty();
    StringBuilder b = new StringBuilder("{");
    b.append("\"id\":").append(it.getId());
    b.append(",\"name\":").append(Json.str(it.getName()));
    b.append(",\"category\":").append(Json.str(it.getCategory()));
    b.append(",\"location\":").append(Json.str(it.getLocation()));
    b.append(",\"purchase\":")
        .append(it.getPurchaseDate() == null ? "null" : Json.str(it.getPurchaseDate().toString()));
    b.append(",\"price\":").append(it.getPrice());
    b.append(",\"store\":").append(Json.str(it.getStore()));
    b.append(",\"warranty\":")
        .append(it.getWarrantyDate() == null ? "null" : Json.str(it.getWarrantyDate().toString()));
    b.append(",\"note\":").append(Json.str(it.getNote()));
    b.append(",\"disposed\":").append(it.isDisposed());
    b.append(",\"disposal\":")
        .append(it.getDisposalDate() == null ? "null" : Json.str(it.getDisposalDate().toString()));// ←「使い切った日」を編集するために、後に追加
    b.append(",\"status\":").append(Json.str(it.getStatus()));
    b.append(",\"location2\":").append(Json.str(it.getLocation2()));
    b.append(",\"daysUntilWarranty\":").append(days == null ? "null" : days);
    b.append("}");
    return b.toString();
  }

  private String errorsJson(List<String> errors) {
    StringBuilder b = new StringBuilder("{\"errors\":[");
    for (int i = 0; i < errors.size(); i++) {
      if (i > 0)
        b.append(",");
      b.append(Json.str(errors.get(i)));
    }
    b.append("]}");
    return b.toString();
  }

  /** "a=1&b=2" 形式の文字列(URLのクエリ)を Map に変換する */
  private Map<String, String> parseQuery(String raw) {
    Map<String, String> map = new LinkedHashMap<>();
    if (raw == null || raw.isEmpty()) {
      return map;
    }
    for (String pair : raw.split("&")) {
      int i = pair.indexOf('=');
      String key = i < 0 ? pair : pair.substring(0, i);
      String value = i < 0 ? "" : pair.substring(i + 1);
      map.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
          URLDecoder.decode(value, StandardCharsets.UTF_8));
    }
    return map;
  }

  private String readBody(HttpExchange ex) throws IOException {
    return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
  }

  private void sendJson(HttpExchange ex, int status, String json) throws IOException {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  // =====================================================================
  // 静的ファイル(HTML/CSS/JS)の配信
  // =====================================================================

  /** static フォルダの中身をそのまま返す。 "/" は index.html にする */
  private void serveStatic(HttpExchange ex, String path) throws IOException {
    if (path.equals("/") || path.isEmpty()) {
      path = "/index.html";
    }
    // ".." を使ったフォルダ抜け出しを防ぐ
    Path file = staticDir.resolve("." + path).normalize();
    if (!file.startsWith(staticDir) || !Files.isRegularFile(file)) {
      sendJson(ex, 404, "{\"error\":\"not found\"}");
      return;
    }
    byte[] bytes = Files.readAllBytes(file);
    ex.getResponseHeaders().set("Content-Type", contentType(file.toString()));
    ex.sendResponseHeaders(200, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  private String contentType(String filename) {
    if (filename.endsWith(".html"))
      return "text/html; charset=UTF-8";
    if (filename.endsWith(".css"))
      return "text/css; charset=UTF-8";
    if (filename.endsWith(".js"))
      return "application/javascript; charset=UTF-8";
    return "application/octet-stream";
  }


}
