package dev.lupa.server.seed;

import dev.lupa.protocol.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes up the rows a test database needs so that stored requests can be sent to it again.
 *
 *   java -cp lupa-server.jar:driver.jar dev.lupa.server.seed.Seed --server URL --token T --app orders \
 *        --jdbc jdbc:postgresql://staging/db --user u --password p [--apply --confirm-test-database]
 *
 * It reads which tables the stored requests used and which ids appeared in their addresses, then adds
 * invented rows for those ids (and parents they point to) where none exist. It never reads, changes or
 * deletes an existing row, and it never needs real data: values are made up from the column's type.
 * Without --apply it only prints what it would add.
 */
public final class Seed {

    private static final Pattern TABLE = Pattern.compile("(?i)\\b(?:from|join|into|update)\\s+([a-z_][\\w.\"]*)");
    private static final Pattern ID = Pattern.compile("\\d+|[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}");

    private final Connection db;
    private final boolean apply;
    private final Map<String, TableInfo> tables = new LinkedHashMap<>();
    private final Set<String> done = new LinkedHashSet<>();
    private final List<String> report = new ArrayList<>();
    private int added;
    private int failed;

    private Seed(Connection db, boolean apply) {
        this.db = db;
        this.apply = apply;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> option = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                boolean flag = i + 1 >= args.length || args[i + 1].startsWith("--");
                option.put(args[i].substring(2), flag ? "true" : args[++i]);
            }
        }
        for (String need : new String[]{"server", "token", "app", "jdbc"}) {
            if (!option.containsKey(need)) {
                System.err.println("missing --" + need + "\nusage: Seed --server URL --token T --app NAME --jdbc URL [--user U --password P] [--apply --confirm-test-database]");
                System.exit(2);
            }
        }
        boolean apply = option.containsKey("apply");
        if (apply && !option.containsKey("confirm-test-database")) {
            System.err.println("--apply writes rows to " + option.get("jdbc") + ". Add --confirm-test-database to say this is a test database, not production.");
            System.exit(2);
        }
        String server = option.get("server").replaceAll("/+$", "");
        String app = option.get("app");
        List<Map<String, Object>> queries = fetch(server, option.get("token"), "/requests/queries?app=" + enc(app));
        List<Map<String, Object>> requests = fetch(server, option.get("token"), "/requests?app=" + enc(app) + "&limit=500");
        Set<String> used = new LinkedHashSet<>();
        for (Map<String, Object> query : queries) {
            Matcher found = TABLE.matcher(Json.string(query, "sql", ""));
            while (found.find()) {
                used.add(plain(found.group(1)));
            }
        }
        try (Connection db = DriverManager.getConnection(option.get("jdbc"), option.getOrDefault("user", ""), option.getOrDefault("password", ""))) {
            db.setAutoCommit(false);
            Seed seed = new Seed(db, apply);
            seed.read();
            Map<String, Set<String>> wanted = seed.wanted(requests, used);
            seed.plan(wanted, used);
            if (apply) {
                db.commit();
            } else {
                db.rollback();
            }
            for (String line : seed.report) {
                System.out.println(line);
            }
            System.out.println((apply ? "Added " : "Would add ") + seed.added + " rows" + (seed.failed > 0 ? ", " + seed.failed + " could not be made (see lines marked FAILED)" : "") + "."
                    + (apply ? "" : " Nothing was written. Add --apply --confirm-test-database to write them."));
        }
    }

    private static String enc(String text) {
        return java.net.URLEncoder.encode(text, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String plain(String name) {
        String last = name.substring(name.lastIndexOf('.') + 1).replace("\"", "");
        return last.toLowerCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> fetch(String server, String token, String path) throws Exception {
        HttpResponse<String> answer = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(server + path))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (answer.statusCode() != 200) {
            throw new IllegalStateException(path + " answered " + answer.statusCode() + ": " + answer.body());
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        String body = answer.body().trim();
        if (body.startsWith("[")) {
            for (Object item : (List<Object>) Json.parse(body)) {
                rows.add((Map<String, Object>) item);
            }
        } else {
            for (String line : body.split("\n")) {
                if (!line.isBlank()) {
                    rows.add(Json.parseObject(line));
                }
            }
        }
        return rows;
    }

    // ---- what the database looks like

    private static final class Column {
        String name;
        int type;
        int size;
        boolean required;
        String parentTable;
        String parentColumn;
    }

    private static final class TableInfo {
        String name;
        String real;
        final Map<String, Column> columns = new LinkedHashMap<>();
        final List<String> key = new ArrayList<>();
    }

    private void read() throws SQLException {
        DatabaseMetaData meta = db.getMetaData();
        try (ResultSet found = meta.getTables(db.getCatalog(), db.getSchema(), "%", new String[]{"TABLE"})) {
            while (found.next()) {
                TableInfo table = new TableInfo();
                table.real = found.getString("TABLE_NAME");
                table.name = table.real.toLowerCase(Locale.ROOT);
                tables.put(table.name, table);
            }
        }
        for (TableInfo table : tables.values()) {
            try (ResultSet columns = meta.getColumns(db.getCatalog(), db.getSchema(), table.real, "%")) {
                while (columns.next()) {
                    Column column = new Column();
                    column.name = columns.getString("COLUMN_NAME");
                    column.type = columns.getInt("DATA_TYPE");
                    column.size = columns.getInt("COLUMN_SIZE");
                    column.required = "NO".equals(columns.getString("IS_NULLABLE"))
                            && columns.getString("COLUMN_DEF") == null && !"YES".equals(columns.getString("IS_AUTOINCREMENT"));
                    table.columns.put(column.name.toLowerCase(Locale.ROOT), column);
                }
            }
            try (ResultSet keys = meta.getPrimaryKeys(db.getCatalog(), db.getSchema(), table.real)) {
                while (keys.next()) {
                    table.key.add(keys.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            try (ResultSet parents = meta.getImportedKeys(db.getCatalog(), db.getSchema(), table.real)) {
                while (parents.next()) {
                    Column column = table.columns.get(parents.getString("FKCOLUMN_NAME").toLowerCase(Locale.ROOT));
                    if (column != null) {
                        column.parentTable = parents.getString("PKTABLE_NAME").toLowerCase(Locale.ROOT);
                        column.parentColumn = parents.getString("PKCOLUMN_NAME").toLowerCase(Locale.ROOT);
                    }
                }
            }
        }
    }

    // ---- which rows the requests need

    private Map<String, Set<String>> wanted(List<Map<String, Object>> requests, Set<String> used) {
        Map<String, Set<String>> wanted = new LinkedHashMap<>();
        for (Map<String, Object> request : requests) {
            String[] part = Json.string(request, "path", "").split("/");
            for (int i = 1; i < part.length; i++) {
                if (!ID.matcher(part[i]).matches()) {
                    continue;
                }
                String table = match(part[i - 1].toLowerCase(Locale.ROOT), used);
                if (table != null) {
                    wanted.computeIfAbsent(table, key -> new LinkedHashSet<>()).add(part[i]);
                }
            }
        }
        return wanted;
    }

    private String match(String word, Set<String> used) {
        for (String candidate : new String[]{word, word + "s", word + "es", word.replaceAll("ies$", "y"), word.replaceAll("s$", ""), word.replace('-', '_')}) {
            if (tables.containsKey(candidate) && (used.isEmpty() || used.contains(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    private void plan(Map<String, Set<String>> wanted, Set<String> used) {
        for (Map.Entry<String, Set<String>> entry : wanted.entrySet()) {
            for (String id : entry.getValue()) {
                ensure(entry.getKey(), id, 0);
                for (TableInfo child : tables.values()) {
                    if (!used.contains(child.name)) {
                        continue;
                    }
                    for (Column column : child.columns.values()) {
                        if (entry.getKey().equals(column.parentTable) && !child.key.isEmpty()) {
                            for (int n = 1; n <= 3; n++) {
                                String childId = String.valueOf(Long.parseLong(digits(id)) * 100 + n);
                                ensureChild(child, column, id, childId);
                            }
                        }
                    }
                }
            }
        }
    }

    private static String digits(String id) {
        return id.matches("\\d+") ? id : String.valueOf(Math.abs(id.hashCode()) % 100000);
    }

    private void ensureChild(TableInfo child, Column link, String parentId, String childId) {
        if (child.key.size() != 1 || child.columns.get(child.key.get(0)).parentTable != null) {
            return;
        }
        insert(child, childId, link.name.toLowerCase(Locale.ROOT), parentId, 0);
    }

    private void ensure(String table, String id, int depth) {
        TableInfo info = tables.get(table);
        if (info == null || depth > 6) {
            return;
        }
        insert(info, id, null, null, depth);
    }

    private void insert(TableInfo table, String id, String forced, String forcedValue, int depth) {
        if (table.key.size() != 1) {
            report.add("skipped " + table.name + ": it has " + (table.key.isEmpty() ? "no" : "a composite") + " primary key");
            return;
        }
        String key = table.key.get(0);
        if (!done.add(table.name + "/" + id)) {
            return;
        }
        try {
            try (PreparedStatement look = db.prepareStatement("select 1 from " + table.real + " where " + table.columns.get(key).name + " = ?")) {
                look.setObject(1, value(table.columns.get(key), id));
                try (ResultSet row = look.executeQuery()) {
                    if (row.next()) {
                        return;
                    }
                }
            }
            List<String> names = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            for (Column column : table.columns.values()) {
                String lower = column.name.toLowerCase(Locale.ROOT);
                Object value;
                if (lower.equals(key)) {
                    value = value(column, id);
                } else if (lower.equals(forced)) {
                    value = value(column, forcedValue);
                } else if (column.parentTable != null) {
                    if (!column.required) {
                        continue;
                    }
                    value = parentValue(column, depth);
                } else if (column.required) {
                    value = invented(column, id);
                } else {
                    continue;
                }
                names.add(column.name);
                values.add(value);
            }
            String sql = "insert into " + table.real + " (" + String.join(", ", names) + ") values (" + "?, ".repeat(names.size()).replaceAll(", $", "") + ")";
            report.add((apply ? "add " : "would add ") + table.name + " " + describe(names, values));
            try (PreparedStatement insert = db.prepareStatement(sql)) {
                for (int i = 0; i < values.size(); i++) {
                    insert.setObject(i + 1, values.get(i));
                }
                insert.executeUpdate();
            }
            added++;
        } catch (SQLException | RuntimeException problem) {
            failed++;
            report.add("FAILED " + table.name + " " + id + ": " + problem.getMessage());
            try {
                db.rollback();
            } catch (SQLException ignored) {
                // the connection is not usable; the next row fails the same way and says so
            }
        }
    }

    private Object parentValue(Column column, int depth) throws SQLException {
        TableInfo parent = tables.get(column.parentTable);
        if (parent == null || parent.key.size() != 1) {
            throw new IllegalStateException("cannot fill " + column.name + ": parent " + column.parentTable + " is unknown or has a composite key");
        }
        try (PreparedStatement any = db.prepareStatement("select min(" + column.parentColumn + ") from " + parent.real);
             ResultSet row = any.executeQuery()) {
            if (row.next() && row.getObject(1) != null) {
                return row.getObject(1);
            }
        }
        Column key = parent.columns.get(parent.key.get(0));
        String id = key.type == Types.VARCHAR || key.type == Types.CHAR ? UUID.randomUUID().toString() : "1";
        ensure(column.parentTable, id, depth + 1);
        return value(parent.columns.get(column.parentColumn), id);
    }

    private static String describe(List<String> names, List<Object> values) {
        StringBuilder text = new StringBuilder("(");
        for (int i = 0; i < names.size(); i++) {
            text.append(i > 0 ? ", " : "").append(names.get(i)).append('=').append(values.get(i));
        }
        return text.append(')').toString();
    }

    private static Object value(Column column, String id) {
        switch (column.type) {
            case Types.TINYINT: case Types.SMALLINT: case Types.INTEGER: return Integer.valueOf(digits(id));
            case Types.BIGINT: case Types.NUMERIC: case Types.DECIMAL: return Long.valueOf(digits(id));
            case Types.OTHER: return UUID.fromString(id.matches("[0-9a-fA-F-]{36}") ? id : UUID.nameUUIDFromBytes(id.getBytes()).toString());
            default: return id;
        }
    }

    private static Object invented(Column column, String id) {
        String name = column.name.toLowerCase(Locale.ROOT);
        switch (column.type) {
            case Types.BOOLEAN: case Types.BIT: return Boolean.TRUE;
            case Types.TINYINT: case Types.SMALLINT: case Types.INTEGER: return 1;
            case Types.BIGINT: return 1L;
            case Types.NUMERIC: case Types.DECIMAL: case Types.DOUBLE: case Types.FLOAT: case Types.REAL: return new java.math.BigDecimal("10.00");
            case Types.DATE: return java.sql.Date.valueOf(java.time.LocalDate.now());
            case Types.TIMESTAMP: case Types.TIMESTAMP_WITH_TIMEZONE: return java.sql.Timestamp.from(java.time.Instant.now());
            case Types.TIME: return java.sql.Time.valueOf(java.time.LocalTime.NOON);
            case Types.OTHER: return UUID.randomUUID();
            default:
                String text = name.contains("email") ? "sample" + id + "@example.invalid" : name.contains("phone") ? "+000000000" : "sample " + name + " " + id;
                return text.length() > column.size && column.size > 0 ? text.substring(0, column.size) : text;
        }
    }
}
