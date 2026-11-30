/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * JdbcTemplate 通用 DAO 基类 —— 替代 Spring Data JPA 的 {@code JpaRepository} 基类能力。
 *
 * <p><b>放在 model-gateway 的理由</b>：本平台只有 model-gateway 与 lead-agent 两处持有持久化实体，
 * 而 lead-agent（及 standalone-mvp）都依赖 model-gateway ⇒ 放这里可被两处共用，且<b>不新增模块</b>。
 * 新增模块会多出一个交付 jar，牵动 SDK 线 T14 的 ProGuard「7 个 thin jar」枚举 —— 那正是本次
 * 降级适配要避免的连带失配。
 *
 * <h2>为什么基类长这样</h2>
 * <ol>
 *   <li><b>列映射靠显式 lambda，不靠反射</b>：交付 jar 过 ProGuard 后字段名会被改写，
 *       Hibernate 的隐式列名推导与 {@code BeanPropertyRowMapper} 都会静默失效。见 {@link Col}。</li>
 *   <li><b>{@code save()} 先查存在性再决定 INSERT/UPDATE</b>：Spring Data 的 {@code save()} 对非 null
 *       主键会先判断存在性。这里<b>不能</b>用「UPDATE 影响行数 == 0 ⇒ INSERT」的写法 ——
 *       MySQL Connector/J 默认（{@code useAffectedRows=false}）返回的是<b>变更</b>行数而非<b>匹配</b>行数，
 *       当实体值与库里完全相同时 UPDATE 返回 0，会被误判成「不存在」进而 INSERT 撞唯一键。
 *       多一次 SELECT 换取跨库确定性，与 JPA 的 merge 语义一致。</li>
 *   <li><b>时间戳在 DAO 侧兜</b>：见 {@link Col.Role}。{@code @UpdateTimestamp} 的列在 UPDATE 时
 *       由本类写 {@code now()} 并回填实体，不依赖 {@code ON UPDATE CURRENT_TIMESTAMP}
 *       （H2 只保证解析该子句，不保证触发，否则 H2/MySQL 会出现静默的行为分叉）。</li>
 * </ol>
 *
 * <p><b>子类写法</b>：把「表名 + 列清单 + 主键列 + 工厂 + 主键读写」作为构造参数传给基类，
 * 基类据此提供 {@code save/findById/findAll/deleteById/delete/count/existsById} 全套实现。
 * 联合主键的子类额外覆写 {@link #keyArgsOf} / {@link #keyArgsFromId}。
 *
 * @param <T>  实体类型（纯 POJO，已去 JPA 注解）
 * @param <ID> 主键类型（单列用列类型；联合主键用专门的键类）
 * @since v1.0.0
 */
public abstract class JdbcDao<T, ID> {
    private final JdbcTemplate jdbc;
    private final String table;
    private final List<Col<T, ?>> cols;
    private final List<Col<T, ?>> keys;
    private final Supplier<T> factory;
    private final Function<T, ID> idGetter;
    private final BiConsumer<T, ID> idSetter;
    private final boolean isGeneratedId;
    private final RowMapper<T> rowMapper;

    /**
     * 完整构造（联合主键用）。
     *
     * @param jdbc         JdbcTemplate
     * @param table        表名
     * @param cols         全部列（顺序即 SELECT 列序）
     * @param keys         主键列（须是 {@code cols} 的子集）
     * @param factory      空实体工厂（行映射用）
     * @param idGetter     实体 → 主键
     * @param idSetter     主键 → 实体（仅自增主键需要）
     * @param isGeneratedId 主键是否由数据库自增生成
     */
    protected JdbcDao(JdbcTemplate jdbc, String table, List<Col<T, ?>> cols, List<Col<T, ?>> keys,
                      Supplier<T> factory, Function<T, ID> idGetter, BiConsumer<T, ID> idSetter,
                      boolean isGeneratedId) {
        this.jdbc = jdbc;
        this.table = table;
        this.cols = cols;
        this.keys = keys;
        this.factory = factory;
        this.idGetter = idGetter;
        this.idSetter = idSetter;
        this.isGeneratedId = isGeneratedId;
        this.rowMapper = buildRowMapper();
    }

    /**
     * 单列主键、非自增的简写构造。
     *
     * @param jdbc     JdbcTemplate
     * @param table    表名
     * @param cols     全部列（顺序即 SELECT 列序）
     * @param key      主键列
     * @param factory  空实体工厂（行映射用）
     * @param idGetter 实体 → 主键
     * @param idSetter 主键 → 实体
     */
    protected JdbcDao(JdbcTemplate jdbc, String table, List<Col<T, ?>> cols, Col<T, ID> key,
                      Supplier<T> factory, Function<T, ID> idGetter, BiConsumer<T, ID> idSetter) {
        this(jdbc, table, cols, List.<Col<T, ?>>of(key), factory, idGetter, idSetter, false);
    }

    /**
     * 单列主键、自增主键的简写构造。
     *
     * @param jdbc        JdbcTemplate
     * @param table       表名
     * @param cols        全部列（顺序即 SELECT 列序）
     * @param key         主键列
     * @param factory     空实体工厂（行映射用）
     * @param idGetter    实体 → 主键
     * @param idSetter    主键 → 实体
     * @param isGeneratedId 主键是否由数据库自增生成
     */
    protected JdbcDao(JdbcTemplate jdbc, String table, List<Col<T, ?>> cols, Col<T, ID> key,
                      Supplier<T> factory, Function<T, ID> idGetter, BiConsumer<T, ID> idSetter,
                      boolean isGeneratedId) {
        this(jdbc, table, cols, List.<Col<T, ?>>of(key), factory, idGetter, idSetter, isGeneratedId);
    }

    // ---------------------------------------------------------------- 子类可覆写

    /**
     * 主键列值（与 {@link #keyCols()} 顺序一致）。默认 = 单列主键。
     *
     * @param entity 实体。
     * @return 主键列值列表。
     */
    protected List<Object> keyArgsOf(T entity) {
        return Collections.singletonList(idGetter.apply(entity));
    }

    /**
     * 由主键对象还原主键列值（与 {@link #keyCols()} 顺序一致）。默认 = 单列主键。
     *
     * @param id 主键。
     * @return 主键列值列表。
     */
    protected List<Object> keyArgsFromId(ID id) {
        return Collections.singletonList(id);
    }

    // ---------------------------------------------------------------- 访问器（子类拼 SQL 用）

    protected final JdbcTemplate jdbc() {
        return jdbc;
    }

    protected final String table() {
        return table;
    }

    /**
     * 表名（加反引号引用）。
     *
     * @return 反引号引用后的表名。
     */
    private String tbl() {
        return q(table);
    }

    /**
     * 标识符引用。反引号是 MySQL 原生语法，H2 的 {@code MODE=MySQL} 同样支持
     * （且实测「反引号引用的小写名」与「不加引号的小写名」在 H2 里是同一个对象）。
     *
     * <p>为什么要统一引用：列名撞上数据库保留字时，不加引号会直接语法错。
     * 实锤例子 —— {@code system_setting.value}：{@code VALUE} 是 H2 2.x 的保留字
     * （MySQL 不是），不引用则 {@code INSERT INTO system_setting (id, value) ...} 在 H2 上必然失败。
     * 统一引用比「哪个列名要引用就单独标记」更省心，也防住将来新增的保留字列名。
     *
     * @param ident 待引用的标识符。
     * @return 反引号引用后的标识符。
     */
    private static String q(String ident) {
        return "`" + ident + "`";
    }

    protected final List<Col<T, ?>> keyCols() {
        return keys;
    }

    /**
     * 行映射器（按 {@link #cols()} 列序、按列名字面量取值，不经反射）。
     *
     * @return 行映射器。
     */
    protected final RowMapper<T> rowMapper() {
        return rowMapper;
    }

    // ---------------------------------------------------------------- CRUD（等价 JpaRepository 基类方法）

    /**
     * 等价 Spring Data {@code save(entity)}：主键为空且自增 ⇒ INSERT；否则先查存在性 ⇒ UPDATE 或 INSERT。
     *
     * @param entity 待保存实体。
     * @return 传入的实体（自增主键已回填 id）
     */
    public T save(T entity) {
        if (isGeneratedId && idGetter.apply(entity) == null) {
            insert(entity, true);
            return entity;
        }
        if (existsByKey(entity)) {
            update(entity);
        } else {
            insert(entity, isGeneratedId);
        }
        return entity;
    }

    /**
     * 按主键查询。
     *
     * @param id 主键。
     * @return 命中时返回实体，否则返回 {@link Optional#empty()}。
     */
    public Optional<T> findById(ID id) {
        List<T> rows = jdbc.query(selectSql() + whereKeySql(), rowMapper, keyArgsFromId(id).toArray());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * 全量查询，按主键列排序（给出确定顺序，避免依赖数据库的默认返回序）。
     *
     * @return 全部实体。
     */
    public List<T> findAll() {
        return jdbc.query(selectSql() + orderByKeySql(), rowMapper);
    }

    /**
     * 按主键删除。
     *
     * @param id 主键。
     */
    public void deleteById(ID id) {
        jdbc.update("DELETE FROM " + tbl() + whereKeySql(), keyArgsFromId(id).toArray());
    }

    /**
     * 等价 {@code delete(entity)}：按实体主键删除。
     *
     * @param entity 待删除实体。
     */
    public void delete(T entity) {
        deleteById(idGetter.apply(entity));
    }

    /**
     * 统计记录总数。
     *
     * @return 记录总数。
     */
    public long count() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + tbl(), Long.class);
        return n == null ? 0L : n;
    }

    /**
     * 判断主键是否存在。
     *
     * @param id 主键。
     * @return 存在返回 {@code true}，否则返回 {@code false}。
     */
    public boolean existsById(ID id) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + tbl() + whereKeySql(), Long.class,
                keyArgsFromId(id).toArray());
        return n != null && n > 0;
    }

    // ---------------------------------------------------------------- 子类可用的查询便利方法

    /**
     * 带参查询（返回列表）。
     *
     * <p><b>G.MET.04/G.COL.02 整改说明</b>：MET.04 禁变长参数、COL.02 禁数组参数，收敛为泛型集合
     * {@code List<Object>}；绑定值经 {@code toArray()} 透传 SQL 占位符 {@code ?}，与 {@link #keyArgsOf}
     * 的 List 契约同款模式，语义零变化；调用点传 {@code Arrays.asList(...)}（可含 null 绑定值）。
     *
     * @param sql  SQL 语句。
     * @param args 绑定参数。
     * @return 查询结果列表。
     */
    protected List<T> query(String sql, List<Object> args) {
        return jdbc.query(sql, rowMapper, args.toArray());
    }

    /**
     * 带参查询（返回首行或空）。
     *
     * <p><b>G.MET.04/G.COL.02 整改说明</b>：同 {@link #query(String, List)}——绑定参数经泛型集合透传，
     * 整改理由详见 query 方法注释。
     *
     * @param sql  SQL 语句。
     * @param args 绑定参数。
     * @return 首行；无结果时返回 {@link Optional#empty()}。
     */
    protected Optional<T> queryOne(String sql, List<Object> args) {
        List<T> rows = jdbc.query(sql, rowMapper, args.toArray());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * 带参查询，且要求结果唯一（0 行 ⇒ empty；&gt;1 行 ⇒ 抛异常）。
     *
     * <p>用于忠实复现 Spring Data 派生查询返回 {@code Optional<T>} 时的语义 —— 那时结果多于一行
     * 会抛 {@code IncorrectResultSizeDataAccessException}，不是「悄悄取第一条」。降级适配的原则是
     * <b>语义等价</b>：宁可暴露同样的错误，也不要静默改变行为。
     *
     * <p><b>G.MET.04/G.COL.02 整改说明</b>：同 {@link #query(String, List)}——绑定参数经泛型集合透传，
     * 整改理由详见 query 方法注释。
     *
     * @param sql  SQL 语句。
     * @param args 绑定参数。
     * @return 唯一结果；无结果时返回 {@link Optional#empty()}。
     */
    protected Optional<T> queryUnique(String sql, List<Object> args) {
        List<T> rows = jdbc.query(sql, rowMapper, args.toArray());
        if (rows.size() > 1) {
            throw new org.springframework.dao.IncorrectResultSizeDataAccessException(1, rows.size());
        }
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * SELECT 语句（显式列序，不用 {@code SELECT *}）。
     *
     * @return SELECT 语句。
     */
    protected String selectSql() {
        return "SELECT " + cols.stream().map(c -> q(c.name)).collect(Collectors.joining(", "))
                + " FROM " + tbl();
    }

    // ---------------------------------------------------------------- 内部

    private RowMapper<T> buildRowMapper() {
        return (rs, rowNum) -> {
            T e = factory.get();
            for (Col<T, ?> c : cols) {
                apply(e, c, SqlValues.read(rs, c.name, c.type));
            }
            return e;
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> void apply(T entity, Col<T, ?> col, Object value) {
        Col erased = col;                       // 原始类型赋值擦除 V，供任意列值回填
        erased.set.accept(entity, value);
    }

    private boolean existsByKey(T entity) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + tbl() + whereKeySql(), Long.class,
                keyArgsOf(entity).toArray());
        return n != null && n > 0;
    }

    private void insert(T entity, boolean shouldReturnGeneratedKey) {
        List<Col<T, ?>> write = new ArrayList<>();
        for (Col<T, ?> c : cols) {
            if (shouldReturnGeneratedKey && isKey(c)) {
                continue;                       // 自增主键由数据库生成
            }
            Object v = c.get.apply(entity);
            if (c.role != Col.Role.NORMAL && v == null) {
                continue;                       // 时间戳列留空 ⇒ 交给 DDL 的 DEFAULT CURRENT_TIMESTAMP
            }
            write.add(c);
        }
        String sql = "INSERT INTO " + table
                + " (" + write.stream().map(c -> q(c.name)).collect(Collectors.joining(", ")) + ")"
                + " VALUES (" + write.stream().map(c -> "?").collect(Collectors.joining(", ")) + ")";
        Object[] args = write.stream().map(c -> c.get.apply(entity)).toArray();

        if (!shouldReturnGeneratedKey) {
            jdbc.update(sql, args);
            return;
        }
        KeyHolder keyHolder = new GeneratedKeyHolder();
        // ⚠️ 用「显式列名」而不是 Statement.RETURN_GENERATED_KEYS：
        // 后者会让驱动把**所有由数据库生成的列**都回传，而我们的表除自增主键外还有
        // created_at 的 DEFAULT CURRENT_TIMESTAMP ⇒ H2 会回传 {ID, CREATED_AT} 两列，
        // KeyHolder.getKey() 直接抛 "The getKey method should only be used when a single key is returned"。
        // 指定列名后两边都只回传主键列。
        String generatedKeyColumn = keys.get(0).name;
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, new String[]{generatedKeyColumn});
            for (int i = 0; i < args.length; i++) {
                SqlValues.bind(ps, i + 1, args[i]);
            }
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key != null) {
            idSetter.accept(entity, castId(Long.valueOf(key.longValue())));
        }
    }

    private void update(T entity) {
        List<Col<T, ?>> write = new ArrayList<>();
        for (Col<T, ?> c : cols) {
            if (isKey(c) || c.role == Col.Role.CREATED_AT) {
                continue;                       // 主键不进 SET；created_at 等价 updatable=false
            }
            if (c.role == Col.Role.UPDATED_AT) {
                applyTimestamp(entity, c, LocalDateTime.now()); // 回填实体，保持内存与库一致
            }
            write.add(c);
        }
        if (write.isEmpty()) {
            return;
        }
        String sql = "UPDATE " + tbl() + " SET "
                + write.stream().map(c -> q(c.name) + " = ?").collect(Collectors.joining(", "))
                + whereKeySql();
        List<Object> args = new ArrayList<>();
        for (Col<T, ?> c : write) {
            args.add(c.get.apply(entity));
        }
        args.addAll(keyArgsOf(entity));
        jdbc.update(sql, args.toArray());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void applyTimestamp(T entity, Col<T, ?> col, LocalDateTime now) {
        Col erased = col;                       // 原始类型赋值擦除 V，供时间戳回填
        erased.set.accept(entity, now);
    }

    private boolean isKey(Col<T, ?> col) {
        for (Col<T, ?> k : keys) {
            if (k.name.equals(col.name)) {
                return true;
            }
        }
        return false;
    }

    private String whereKeySql() {
        return " WHERE " + keys.stream().map(c -> q(c.name) + " = ?").collect(Collectors.joining(" AND "));
    }

    private String orderByKeySql() {
        return " ORDER BY " + keys.stream().map(c -> q(c.name)).collect(Collectors.joining(", "));
    }

    private ID castId(Long generated) {
        return castIdOf(keys.get(0).type, generated);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <I> I castIdOf(Class type, Object generated) {
        Class<I> typed = type;
        return typed.cast(generated);
    }
}
