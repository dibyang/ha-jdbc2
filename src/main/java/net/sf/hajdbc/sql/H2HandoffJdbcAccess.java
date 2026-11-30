package net.sf.hajdbc.sql;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.DatabaseMetaData;
import java.sql.ParameterMetaData;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Wrapper;
import java.util.UUID;
import java.util.regex.Pattern;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator;

/** 仅对已启用交接的 H2 集群保护正常 JDBC API 可返回的非代理句柄。 */
final class H2HandoffJdbcAccess {
  private H2HandoffJdbcAccess() {}
  private static final Pattern CONTROL = Pattern.compile("(?is)^(?:CALL|BEGIN|COMMIT|ROLLBACK|SAVEPOINT|RELEASE|PREPARE|RUNSCRIPT|SHUTDOWN|START\\s+TRANSACTION|SET\\s+AUTOCOMMIT)\\b");
  private static final Pattern EFFECTFUL_QUERY = Pattern.compile("(?i)\\b(?:NEXTVAL|NEXT\\s+VALUE|CSVWRITE|FILE_WRITE|LINK_SCHEMA|(?:FINAL|OLD|NEW)\\s+TABLE)\\b");
  private static final Pattern PREPARED = Pattern.compile("(?i)^(?:SELECT|INSERT|UPDATE|DELETE|MERGE)\\b");
  private static final String IDENTIFIER = "(?:[A-Za-z_][A-Za-z0-9_]*|`[A-Za-z_][A-Za-z0-9_]*`)";
  private static final Pattern STARTUP_TABLE = Pattern.compile("(?is)^\\s*CREATE\\s+TABLE\\s+IF\\s+NOT\\s+EXISTS\\s+"
      + IDENTIFIER + "\\s*\\((.*)\\)\\s*;?\\s*$");
  private static final Pattern STARTUP_COLUMN = Pattern.compile("(?i)\\s*" + IDENTIFIER
      + "\\s+(?:(?:BIGINT\\(20\\)|INT\\(10\\))(?:\\s+UNSIGNED)?|VARCHAR\\(256\\))"
      + "(?:\\s+NOT\\s+NULL)?(?:\\s+PRIMARY\\s+KEY)?\\s*");

  /** Manager 创建 IO 统计表的简单列定义；表达式、函数、子查询和多语句不属于此路径。 */
  static boolean startupTable(String sql) {
    if (sql == null || sql.length() > 2048) return false;
    java.util.regex.Matcher table = STARTUP_TABLE.matcher(sql);
    if (!table.matches()) return false;
    for (String column : table.group(1).split(",", -1)) if (!STARTUP_COLUMN.matcher(column).matches()) return false;
    return true;
  }

  interface Call { Object run() throws Throwable; }
  interface Untracked { void check() throws SQLException; }

  static H2RecoveryCoordinator<?, ?> active(DatabaseCluster<?, ?> cluster) {
    H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(cluster);
    return recovery != null && recovery.tracksHandoffWrites() ? recovery : null;
  }

  static boolean inspect(Method method) {
    String name = method.getName();
    Class<?> type = method.getDeclaringClass();
    return type == Wrapper.class || type == DatabaseMetaData.class && method.getReturnType() == ResultSet.class
        || name.equals("getGeneratedKeys") || name.equals("getObject") || name.equals("getArray")
        || name.equals("getMetaData") || name.equals("getParameterMetaData") || name.equals("createStruct")
        || type == Array.class && name.equals("getResultSet")
        || name.equals("abort") || name.equals("prepareCall") || name.equals("getXAConnection") || takesSql(method);
  }

  private static boolean takesSql(Method method) {
    String name = method.getName();
    return (name.equals("prepareStatement") || name.startsWith("execute") || name.equals("addBatch"))
        && method.getParameterCount() > 0 && method.getParameterTypes()[0] == String.class;
  }

  /** JDBC executeQuery/read-only 游标不能代表 SQL 无副作用；这里只覆盖 Manager 已确认的 SQL 范围。 */
  private static boolean opaqueSql(String name, String sql) {
    if (sql == null) return true;
    String plain = sqlText(sql);
    if (plain == null) return true;
    String body = plain.trim();
    if (body.endsWith(";")) body = body.substring(0, body.length() - 1);
    if (body.indexOf(';') >= 0 || body.startsWith("{") || CONTROL.matcher(body).find()
        || body.regionMatches(true, 0, "CREATE", 0, 6)) return true;
    boolean select = body.regionMatches(true, 0, "SELECT", 0, 6);
    if (name.equals("executeQuery") && !select) return true;
    if (name.equals("prepareStatement") && !PREPARED.matcher(body).find()) return true;
    return (select || name.equals("prepareStatement")) && EFFECTFUL_QUERY.matcher(body).find();
  }

  /** 忽略字符串字面量和注释中的分号或关键字，保留实际 SQL 的词边界。 */
  private static String sqlText(String sql) {
    StringBuilder text = new StringBuilder(sql.length());
    for (int i = 0; i < sql.length();) {
      char c = sql.charAt(i++);
      char next = i < sql.length() ? sql.charAt(i) : 0;
      if ((c == '-' && next == '-') || (c == '/' && next == '/')) {
        while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
        text.append(' ');
      } else if (c == '/' && next == '*') {
        int end = sql.indexOf("*/", i + 1), nested = sql.indexOf("/*", i + 1);
        if (end < 0 || (nested >= 0 && nested < end)) return null;
        i = end + 2;
        text.append(' ');
      } else if (c == '\'' || c == '"') {
        // 引号标识符保留名称，用于识别带引号的序列/函数；其余字面量不参与自检。
        text.append(' ');
        boolean closed = false;
        while (i < sql.length()) {
          char v = sql.charAt(i++);
          if (v == c) {
            if (i < sql.length() && sql.charAt(i) == c) i++;
            else { closed = true; break; }
          } else if (c == '"') text.append(v);
        }
        if (!closed) return null;
        text.append(' ');
      } else {
        text.append(c);
      }
    }
    return text.toString();
  }

  static Object invoke(Object proxy, Method method, Object[] args, Untracked untracked,
      Call original) throws Throwable {
    String name = method.getName();
    if (method.getDeclaringClass() == Wrapper.class && args[0] instanceof Class && ((Class<?>) args[0]).isInstance(proxy))
      return name.equals("unwrap") ? proxy : Boolean.TRUE;
    if (name.equals("abort") || name.equals("prepareCall") || name.equals("getXAConnection")
        || takesSql(method) && opaqueSql(name, (String) args[0]))
      untracked.check();
    Object value = original.run();
    if (value == null || isHaProxy(value)) return value;
    if (name.equals("unwrap") || name.equals("createStruct") || (name.equals("getObject") || name.equals("getArray")) && !scalar(value)) {
      untracked.check();
      return value;
    }
    Class<?> type = method.getReturnType();
    if (type == ResultSet.class || type == ResultSetMetaData.class || type == ParameterMetaData.class) {
      return readView(type, value, untracked, proxy instanceof Statement ? (Statement) proxy : null);
    }
    return value;
  }

  private static boolean isHaProxy(Object value) {
    return Proxy.isProxyClass(value.getClass()) && Proxy.getInvocationHandler(value) instanceof InvocationHandler;
  }

  // 未知驱动对象可以持有物理连接。判断具体类型，避免放过自定义 Number/Date 子类。
  private static boolean scalar(Object value) {
    Class<?> c = value.getClass();
    return c == String.class || c == Boolean.class || c == Byte.class || c == Short.class || c == Integer.class
        || c == Long.class || c == Float.class || c == Double.class || c == BigDecimal.class || c == byte[].class
        || c == java.sql.Date.class || c == java.sql.Time.class || c == java.sql.Timestamp.class || c == UUID.class
        || c.getName().startsWith("java.time.") && c.getClassLoader() == null;
  }

  /** 元数据/生成键游标没有普通结果集的 HA 父工厂；保留流式读取和 close，封住反查物理语句。 */
  private static Object readView(Class<?> type, Object value, Untracked untracked, Statement parent) {
    return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (view, method, args) -> {
      String name = method.getName();
      if (method.getDeclaringClass() == Object.class) {
        if (name.equals("equals")) return view == args[0];
        if (name.equals("hashCode")) return System.identityHashCode(view);
        return "HA-JDBC " + type.getSimpleName();
      }
      if (name.equals("getStatement") && parent != null) return parent;
      if (name.equals("unwrap") || name.equals("isWrapperFor")) {
        if (args[0] instanceof Class && ((Class<?>) args[0]).isInstance(view))
          return name.equals("unwrap") ? view : Boolean.TRUE;
      }
      if (type == ResultSet.class && (name.startsWith("update") || name.equals("insertRow") || name.equals("deleteRow")))
        untracked.check();
      Object result;
      try { result = method.invoke(value, args); }
      catch (InvocationTargetException e) { throw e.getCause(); }
      if (result instanceof ResultSetMetaData && method.getReturnType() == ResultSetMetaData.class)
        return readView(ResultSetMetaData.class, result, untracked, null);
      if (result != null && (name.equals("unwrap") || name.equals("getStatement") || name.equals("getObject") && !scalar(result)
          || result instanceof Blob || result instanceof Clob || result instanceof Array || result instanceof Ref || result instanceof SQLXML))
        untracked.check();
      return result;
    });
  }
}
