package com.foliotrack.service;

import com.foliotrack.exception.QueryRejectedException;
import com.foliotrack.exception.QueryRejectedException.Reason;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.BooleanValue;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateTimeLiteralExpression;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExtractExpression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeKeyExpression;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Concat;
import net.sf.jsqlparser.expression.operators.arithmetic.Division;
import net.sf.jsqlparser.expression.operators.arithmetic.Modulo;
import net.sf.jsqlparser.expression.operators.arithmetic.Multiplication;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.expression.operators.relational.OldOracleJoinBinaryExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.expression.RowConstructor;
import net.sf.jsqlparser.expression.operators.relational.SupportsOldOracleJoinSyntax;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.create.table.ColDataType;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.Distinct;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Offset;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

// Checks LLM-generated SQL before it is run. It is ALLOW-listed, not block-listed: the query is parsed, and every
// node of the parse tree must be something on the list below. Anything else (a clause, an expression type, a
// function, a cast, a table this class has never heard of) is refused. Fail closed: a legitimate question that
// trips a rule just gets a "rephrase" error, while a hostile query that slipped through could leak data.
//
// It is still only the first line of defence. ReadOnlyQueryExecutor and the database stop the same attacks again
// if this class is ever bypassed (read-only role on four views, read-only transaction, revoked set_config,
// timeouts): see AskDatabaseGuardIT.
//
// What is allowed, and why (everything else is rejected):
//  - one plain SELECT (no WITH, UNION/INTERSECT/EXCEPT, VALUES, or anything after it);
//  - FROM / JOIN: the four v_my_* views by bare, unquoted name, or a parenthesised subquery over them; inner,
//    left, right, full, cross and comma joins with ON or USING; at most MAX_JOINS joins per SELECT;
//  - WHERE, GROUP BY (plain expressions), HAVING, ORDER BY, LIMIT / OFFSET with integer literals, DISTINCT;
//  - columns that exist in the views, and the query's own aliases (plain identifiers). This also keeps out SQL
//    "special values" PostgreSQL evaluates without parentheses, such as current_user or current_schema;
//  - literals: numbers, NULL, booleans, plain '...' strings, DATE/TIMESTAMP '...';
//  - operators: + - * / %, ||, unary + and -, comparisons, AND/OR/NOT, BETWEEN, IN, IS [NOT] NULL, LIKE/ILIKE
//    (no ESCAPE), EXISTS; CASE; EXTRACT; INTERVAL; CURRENT_DATE / CURRENT_TIMESTAMP;
//  - CAST / :: to ALLOWED_CAST_TYPES;
//  - functions in ALLOWED_FUNCTIONS, called plainly: name(args) or name(DISTINCT args) or count(*).
//
// Two complementary techniques make that a whitelist rather than a list of known-bad things:
//  1. the walk over expressions and FROM items is a pattern-matching switch whose last branch is
//     `default -> reject`, so a node type with no case is refused;
//  2. a SELECT, table, join or function carries many optional parts (FOR UPDATE, INTO, WINDOW, FETCH, FILTER,
//     ORDER BY inside an aggregate, hints...). Rather than check each, we REBUILD the node from only the parts we
//     allow and compare its SQL text with the original: anything we didn't copy makes the two differ.
// Both keep working after a JSqlParser upgrade adds node types or fields: new things are refused, not allowed.
// jsqlparser is pinned in pom.xml; an upgrade must rerun SqlValidatorTest (see README).
@Component
public class SqlValidator {

    public static final Set<String> ALLOWED_VIEWS =
            Set.of("v_my_account", "v_my_holdings", "v_my_orders", "v_my_transactions");

    // Every column of the four views. AskDatabaseGuardIT checks this against the real views, so a migration that
    // changes a view can't silently drift from it.
    public static final Set<String> VIEW_COLUMNS = Set.of(
            "name", "cash_balance", "realized_pnl_total",
            "symbol", "instrument_name", "quantity", "avg_cost", "current_price", "market_value", "cost_basis",
            "unrealized_pnl",
            "order_id", "side", "price_at_execution", "status", "rejection_reason", "created_at", "realized_pnl",
            "transaction_id", "type", "amount");

    // Pure functions whose output size is bounded by their input, and that answer portfolio questions.
    // Deliberately NOT allowed (examples, not a complete list; anything unlisted is refused anyway):
    //  - set-returning functions (generate_series, unnest, json_each): unbounded rows;
    //  - string/array builders (repeat, lpad, string_agg, array_agg, json_agg): unbounded output from small input;
    //  - settings (set_config, current_setting): could switch app.user_id or reveal configuration;
    //  - server, file, admin and catalog functions (pg_*, lo_*, dblink, *_to_xml, version, has_*_privilege);
    //  - regular expressions (regexp_*): catastrophic backtracking;
    //  - random(), nextval(): not read-only in spirit, and never needed for a portfolio question.
    static final Set<String> ALLOWED_FUNCTIONS = Set.of(
            "count", "sum", "avg", "min", "max",
            "coalesce", "nullif", "greatest", "least",
            "round", "abs", "ceil", "ceiling", "floor", "trunc",
            "lower", "upper", "length",
            "date_trunc", "date_part", "to_char", "now");

    // Plain value types. Not catalog types (regclass, regproc, oid: object lookups by name), not xml/json
    // (parsers, large values), not arrays.
    static final Set<String> ALLOWED_CAST_TYPES = Set.of(
            "numeric", "decimal", "integer", "int", "bigint", "smallint", "text", "varchar", "date", "timestamp",
            "timestamptz", "boolean", "interval");

    private static final Set<String> ALLOWED_TIME_KEYS = Set.of("current_date", "current_timestamp");

    // SQL special values that PostgreSQL evaluates when written as a bare word. Never allowed as an alias, so an
    // alias can't make one of them look like a legitimate column reference.
    private static final Set<String> SPECIAL_VALUE_NAMES = Set.of(
            "user", "current_user", "session_user", "current_role", "system_user", "current_schema",
            "current_catalog", "current_date", "current_time", "current_timestamp", "localtime", "localtimestamp");

    // Limits. The longest few-shot example is ~180 characters and 3 levels deep, so these leave plenty of room.
    public static final int MAX_ROWS = 100;
    static final int MAX_LENGTH = 1000;
    static final int MAX_PAREN_DEPTH = 8;
    static final int MAX_NODES = 250;
    static final int MAX_DEPTH = 20;
    static final int MAX_JOINS = 3;
    private static final long PARSE_TIMEOUT_MILLIS = 2000;

    private static final Pattern STARTS_WITH_SELECT = Pattern.compile("^SELECT\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    // A type name with optional numeric arguments: numeric, numeric (12, 2), varchar (20)
    private static final Pattern CAST_TYPE = Pattern.compile("([a-z]+)(\\s*\\(\\s*[0-9]{1,3}\\s*(,\\s*[0-9]{1,3}\\s*)?\\))?");
    private static final Pattern WORD = Pattern.compile("[A-Za-z]{1,20}");
    // The text of DATE '...' / TIMESTAMP '...' and of INTERVAL '...': digits, letters, spaces and : . - + only
    private static final Pattern SIMPLE_QUOTED = Pattern.compile("'[0-9A-Za-z :.+-]{1,40}'");

    /**
     * Returns the query wrapped in a row limit, ready to run, or throws QueryRejectedException. The limit is one
     * above MAX_ROWS so the caller can tell a result that was cut off from one that had exactly MAX_ROWS rows.
     */
    public String validateAndWrap(String sql) {
        String query = checkText(sql);

        Statement statement = parse(query);
        // PlainSelect exactly: not a UNION (SetOperationList), VALUES, parenthesised or WITH statement
        if (statement == null || statement.getClass() != PlainSelect.class) {
            throw reject(Reason.NOT_A_SELECT);
        }
        new Walk().query((PlainSelect) statement);

        // The outer LIMIT caps the result even if the generated query has no limit (or a huge one)
        return "SELECT * FROM (" + query + ") q LIMIT " + (MAX_ROWS + 1);
    }

    // ---------- Checks on the raw text, before parsing (cheap, and independent of the parser) ----------

    private static String checkText(String sql) {
        if (sql == null || sql.isBlank()) {
            throw reject(Reason.EMPTY);
        }
        String query = sql.strip();
        if (query.length() > MAX_LENGTH) {
            throw reject(Reason.TOO_LONG);
        }
        // No ';' means no second statement can be stacked after the first; no comments means nothing can be hidden
        if (query.contains(";") || query.contains("--") || query.contains("/*")) {
            throw reject(Reason.COMMENT_OR_SEMICOLON);
        }
        int depth = 0;
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (!isAllowedCharacter(c)) {
                throw reject(Reason.DISALLOWED_CHARACTER);
            }
            depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            if (depth > MAX_PAREN_DEPTH) {
                throw reject(Reason.TOO_DEEPLY_NESTED);
            }
        }
        if (!STARTS_WITH_SELECT.matcher(query).find()) {
            throw reject(Reason.NOT_A_SELECT);
        }
        return query;
    }

    // Printable ASCII and ordinary whitespace only, which rules out homoglyphs, invisible characters and NUL.
    // Also refused, because they change how the text is read before PostgreSQL's parser sees what we validated:
    //  "  quoted identifiers (case and reserved-word tricks, U&"..." escapes)
    //  \  backslash escapes (E'...', U&'...')
    //  $  dollar quoting ($$...$$) and positional parameters
    //  ` { } ?  backquotes, JDBC escape syntax ({fn ...}) and placeholders, which the driver itself rewrites
    private static boolean isAllowedCharacter(char c) {
        if (c == '\n' || c == '\r' || c == '\t') {
            return true;
        }
        return c >= 0x20 && c <= 0x7E && "\"\\$`{}?".indexOf(c) < 0;
    }

    private static Statement parse(String query) {
        try {
            return CCJSqlParserUtil.parse(query, parser -> parser.withTimeOut(PARSE_TIMEOUT_MILLIS));
        } catch (Exception e) {
            // JSQLParserException, a parser timeout, or anything unexpected inside the parser: fail closed
            throw reject(Reason.UNPARSEABLE);
        }
    }

    private static QueryRejectedException reject(Reason reason) {
        return new QueryRejectedException(reason);
    }

    // ---------- The walk over the parse tree (one instance per query) ----------

    private static final class Walk {

        private int nodes;
        private final Set<String> columnAliases = new HashSet<>();
        private final Set<String> referencedColumns = new HashSet<>();

        void query(PlainSelect select) {
            select(select, 0);
            // Checked at the end, because an alias may be defined after (ORDER BY) or inside (a derived table) the
            // place it is used
            for (String column : referencedColumns) {
                if (!VIEW_COLUMNS.contains(column) && !columnAliases.contains(column)) {
                    throw reject(Reason.DISALLOWED_IDENTIFIER);
                }
            }
        }

        private void count(int depth) {
            if (++nodes > MAX_NODES || depth > MAX_DEPTH) {
                throw reject(Reason.TOO_COMPLEX);
            }
        }

        // ---------- SELECT ----------

        private void select(PlainSelect s, int depth) {
            count(depth);
            requireOnlyAllowedParts(s, rebuild(s));
            int next = depth + 1;

            Distinct distinct = s.getDistinct();
            if (distinct != null && (isNotEmpty(distinct.getOnSelectItems()) || distinct.isUseUnique())) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            for (SelectItem<?> item : s.getSelectItems()) {
                selectItem(item, next);
            }
            if (s.getFromItem() != null) {
                fromItem(s.getFromItem(), next);
            }
            if (s.getJoins() != null) {
                if (s.getJoins().size() > MAX_JOINS) {
                    throw reject(Reason.TOO_COMPLEX);
                }
                for (Join join : s.getJoins()) {
                    join(join, next);
                }
            }
            optional(s.getWhere(), next);
            GroupByElement groupBy = s.getGroupBy();
            if (groupBy != null) {
                if (isNotEmpty(groupBy.getGroupingSets()) || groupBy.isMysqlWithRollup()) {
                    throw reject(Reason.DISALLOWED_CONSTRUCT);
                }
                for (Object e : groupBy.getGroupByExpressionList()) {
                    expression((Expression) e, next);
                }
            }
            optional(s.getHaving(), next);
            if (s.getOrderByElements() != null) {
                for (OrderByElement order : s.getOrderByElements()) {
                    if (order.isMysqlWithRollup()) {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                    expression(order.getExpression(), next);
                }
            }
            Limit limit = s.getLimit();
            if (limit != null && (!(limit.getRowCount() instanceof LongValue) || limit.getOffset() != null
                    || limit.getByExpressions() != null)) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            Offset offset = s.getOffset();
            if (offset != null && (!(offset.getOffset() instanceof LongValue) || offset.getOffsetParam() != null)) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
        }

        // Only the parts we allow. Anything else the parser attached (WITH, INTO, FOR UPDATE/SHARE, WINDOW,
        // QUALIFY, FETCH, TOP, hints, ...) is missing from the copy, so its SQL differs from the original.
        private static PlainSelect rebuild(PlainSelect s) {
            PlainSelect copy = new PlainSelect();
            copy.setDistinct(s.getDistinct());
            copy.setSelectItems(s.getSelectItems());
            copy.setFromItem(s.getFromItem());
            copy.setJoins(s.getJoins());
            copy.setWhere(s.getWhere());
            copy.setGroupByElement(s.getGroupBy());
            copy.setHaving(s.getHaving());
            copy.setOrderByElements(s.getOrderByElements());
            copy.setLimit(s.getLimit());
            copy.setOffset(s.getOffset());
            return copy;
        }

        private void selectItem(SelectItem<?> item, int depth) {
            columnAlias(item.getAlias());
            Expression e = item.getExpression();
            if (e instanceof AllTableColumns all) {
                qualifier(all.getTable());
            } else if (e instanceof AllColumns all) {
                // plain *, not "* EXCEPT (...)" or "* REPLACE (...)"
                if (!all.toString().equals("*")) {
                    throw reject(Reason.DISALLOWED_CONSTRUCT);
                }
            } else {
                expression(e, depth);
            }
        }

        // ---------- FROM and JOIN ----------

        private void fromItem(FromItem item, int depth) {
            count(depth);
            switch (item) {
                case Table table -> view(table);
                // LateralSubSelect is a ParenthesedSelect, so it must be refused before the case below matches it
                case LateralSubSelect ignored -> throw reject(Reason.DISALLOWED_SOURCE);
                case ParenthesedSelect subquery -> subquery(subquery, depth);
                // Deny by default: function tables (generate_series), VALUES, (a JOIN b), and any FROM item a
                // future JSqlParser adds
                default -> throw reject(Reason.DISALLOWED_SOURCE);
            }
        }

        private void view(Table table) {
            // Exactly one name part: no schema (public.users), no database, nothing quoted (refused earlier)
            if (table.getClass() != Table.class || table.getNameParts().size() != 1
                    || !IDENTIFIER.matcher(table.getName()).matches()
                    || !ALLOWED_VIEWS.contains(table.getName().toLowerCase(Locale.ROOT))) {
                throw reject(Reason.DISALLOWED_SOURCE);
            }
            tableAlias(table.getAlias());
            Table copy = new Table(table.getName());
            copy.setAlias(table.getAlias());
            requireOnlyAllowedParts(table, copy);
        }

        private void join(Join join, int depth) {
            Join copy = new Join()
                    .withRightItem(join.getRightItem())
                    .withUsingColumns(join.getUsingColumns())
                    .withSimple(join.isSimple())
                    .withInner(join.isInner())
                    .withOuter(join.isOuter())
                    .withLeft(join.isLeft())
                    .withRight(join.isRight())
                    .withFull(join.isFull())
                    .withCross(join.isCross());
            copy.setOnExpressions(join.getOnExpressions());
            // refuses NATURAL, APPLY, SEMI, STRAIGHT_JOIN, window joins and join hints
            requireOnlyAllowedParts(join, copy);

            fromItem(join.getRightItem(), depth);
            for (Expression on : join.getOnExpressions()) {
                expression(on, depth);
            }
            if (join.getUsingColumns() != null) {
                for (Column column : join.getUsingColumns()) {
                    column(column);
                }
            }
        }

        private void subquery(ParenthesedSelect subquery, int depth) {
            Select inner = subquery.getSelect();
            if (subquery.getClass() != ParenthesedSelect.class || inner == null
                    || inner.getClass() != PlainSelect.class) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            tableAlias(subquery.getAlias());
            ParenthesedSelect copy = new ParenthesedSelect();
            copy.setSelect(inner);
            copy.setAlias(subquery.getAlias());
            requireOnlyAllowedParts(subquery, copy);
            select((PlainSelect) inner, depth + 1);
        }

        // ---------- Expressions ----------

        private void optional(Expression e, int depth) {
            if (e != null) {
                expression(e, depth);
            }
        }

        private void expression(Expression e, int depth) {
            count(depth);
            int next = depth + 1;
            switch (e) {
                case Column column -> column(column);
                case LongValue ignored -> {
                }
                case DoubleValue ignored -> {
                }
                case NullValue ignored -> {
                }
                case BooleanValue ignored -> {
                }
                // A plain '...' string. A prefix means E'', N'', X'', B'' or U&'' (escape and bit-string forms).
                case StringValue string -> {
                    if (string.getPrefix() != null) {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                }
                case DateTimeLiteralExpression literal -> {
                    if (!SIMPLE_QUOTED.matcher(literal.getValue()).matches()) {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                }
                case Addition _, Subtraction _, Multiplication _, Division _, Modulo _, Concat _,
                     AndExpression _, OrExpression _ -> binary((BinaryExpression) e, next);
                case EqualsTo _, NotEqualsTo _, GreaterThan _, GreaterThanEquals _, MinorThan _,
                     MinorThanEquals _ -> comparison((OldOracleJoinBinaryExpression) e, next);
                case NotExpression not -> expression(not.getExpression(), next);
                case SignedExpression signed -> {
                    if (signed.getSign() != '-' && signed.getSign() != '+') {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                    expression(signed.getExpression(), next);
                }
                case Between between -> {
                    expression(between.getLeftExpression(), next);
                    expression(between.getBetweenExpressionStart(), next);
                    expression(between.getBetweenExpressionEnd(), next);
                }
                case InExpression in -> in(in, next);
                case IsNullExpression isNull -> expression(isNull.getLeftExpression(), next);
                case LikeExpression like -> like(like, next);
                case ExistsExpression exists -> {
                    if (!(exists.getRightExpression() instanceof ParenthesedSelect subquery)) {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                    subquery(subquery, next);
                }
                case CaseExpression caseExpression -> caseExpression(caseExpression, next);
                case CastExpression cast -> cast(cast, next);
                case ExtractExpression extract -> {
                    if (!WORD.matcher(extract.getName()).matches()) {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                    expression(extract.getExpression(), next);
                }
                case IntervalExpression interval -> interval(interval, next);
                case TimeKeyExpression timeKey -> {
                    if (!ALLOWED_TIME_KEYS.contains(timeKey.getStringValue().toLowerCase(Locale.ROOT))) {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                }
                case Function function -> function(function, next);
                case Parenthesis parenthesis -> expression(parenthesis.getExpression(), next);
                // ROW(...) is a ParenthesedExpressionList, so it must be refused before the case below
                case RowConstructor<?> ignored -> throw reject(Reason.DISALLOWED_CONSTRUCT);
                // (x) is a parenthesised expression; (x, y) would be a row value: only allowed as an IN list
                case ParenthesedExpressionList<?> list -> {
                    if (list.size() != 1) {
                        throw reject(Reason.DISALLOWED_CONSTRUCT);
                    }
                    expression(list.getFirst(), next);
                }
                case LateralSubSelect ignored -> throw reject(Reason.DISALLOWED_CONSTRUCT);
                case ParenthesedSelect subquery -> subquery(subquery, next);
                // DENY BY DEFAULT. Every expression type without a case above is refused: window functions,
                // FILTER, regex and SIMILAR TO, IS DISTINCT FROM, ANY/ALL, arrays, JSON operators, bitwise
                // operators, user variables, and whatever a future JSqlParser version adds.
                default -> throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
        }

        private void binary(BinaryExpression e, int depth) {
            expression(e.getLeftExpression(), depth);
            expression(e.getRightExpression(), depth);
        }

        // Comparisons can carry Oracle's (+) outer-join marker or a PRIOR operator: neither is PostgreSQL
        private void comparison(OldOracleJoinBinaryExpression e, int depth) {
            if (e.getOldOracleJoinSyntax() != SupportsOldOracleJoinSyntax.NO_ORACLE_JOIN
                    || e.getOraclePriorPosition() != SupportsOldOracleJoinSyntax.NO_ORACLE_PRIOR) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            binary(e, depth);
        }

        private void in(InExpression in, int depth) {
            if (in.isGlobal() || in.getOldOracleJoinSyntax() != SupportsOldOracleJoinSyntax.NO_ORACLE_JOIN
                    || in.getOraclePriorPosition() != SupportsOldOracleJoinSyntax.NO_ORACLE_PRIOR) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            expression(in.getLeftExpression(), depth);
            switch (in.getRightExpression()) {
                case RowConstructor<?> ignored -> throw reject(Reason.DISALLOWED_CONSTRUCT);
                case ParenthesedExpressionList<?> list -> {
                    for (Expression item : list) {
                        expression(item, depth);
                    }
                }
                case ParenthesedSelect subquery -> subquery(subquery, depth);
                default -> throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
        }

        private void like(LikeExpression like, int depth) {
            LikeExpression.KeyWord keyWord = like.getLikeKeyWord();
            if ((keyWord != LikeExpression.KeyWord.LIKE && keyWord != LikeExpression.KeyWord.ILIKE)
                    || like.getEscape() != null || like.isUseBinary()) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            binary(like, depth);
        }

        private void caseExpression(CaseExpression c, int depth) {
            optional(c.getSwitchExpression(), depth);
            for (WhenClause when : c.getWhenClauses()) {
                count(depth);
                expression(when.getWhenExpression(), depth + 1);
                expression(when.getThenExpression(), depth + 1);
            }
            optional(c.getElseExpression(), depth);
        }

        private void cast(CastExpression cast, int depth) {
            ColDataType type = cast.getColDataType();
            // The parser keeps type arguments in the name, e.g. "numeric (12, 2)": split off and check them
            var typeName = type == null || type.getDataType() == null ? null
                    : CAST_TYPE.matcher(type.getDataType().toLowerCase(Locale.ROOT));
            if (typeName == null || !typeName.matches() || !ALLOWED_CAST_TYPES.contains(typeName.group(1))
                    || isNotEmpty(type.getArgumentsStringList()) || isNotEmpty(type.getArrayData())
                    || type.getCharacterSet() != null || isNotEmpty(cast.getColumnDefinitions())
                    || cast.getFormat() != null) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            // Only the three PostgreSQL spellings: CAST(x AS t), x::t, and a typed literal such as
            // DATE '2026-01-01'. Not TRY_CAST, SAFE_CAST or other dialects' variants.
            Expression value = cast.getLeftExpression();
            String left = value.toString();
            String text = cast.toString();
            boolean castKeyword = cast.isUseCastKeyword() && text.equals("CAST(" + left + " AS " + type + ")");
            boolean doubleColon = !cast.isUseCastKeyword() && text.equals(left + "::" + type);
            boolean typedLiteral = !cast.isUseCastKeyword() && text.equals(type + " " + left)
                    && value instanceof StringValue literal && literal.getPrefix() == null
                    && SIMPLE_QUOTED.matcher(left).matches();
            if (!castKeyword && !doubleColon && !typedLiteral) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            expression(value, depth);
        }

        // interval '30 days' or INTERVAL '1' DAY: a short literal of digits, letters and spaces
        private void interval(IntervalExpression interval, int depth) {
            if (interval.getIntervalType() != null && !WORD.matcher(interval.getIntervalType()).matches()) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
            if (interval.getExpression() != null) {
                if (!(interval.getExpression() instanceof StringValue)
                        && !(interval.getExpression() instanceof LongValue)) {
                    throw reject(Reason.DISALLOWED_CONSTRUCT);
                }
                expression(interval.getExpression(), depth);
            } else if (interval.getParameter() == null
                    || !SIMPLE_QUOTED.matcher(interval.getParameter()).matches()) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
        }

        private void function(Function function, int depth) {
            List<String> name = function.getMultipartName();
            // One name part (pg_catalog.set_config is two), and on the allowlist
            if (function.getClass() != Function.class || name == null || name.size() != 1
                    || !IDENTIFIER.matcher(name.getFirst()).matches()
                    || !ALLOWED_FUNCTIONS.contains(name.getFirst().toLowerCase(Locale.ROOT))) {
                throw reject(Reason.DISALLOWED_FUNCTION);
            }
            // Only name(args), name(DISTINCT args) and count(*): refuses FILTER, ORDER BY / LIMIT inside the
            // call, KEEP, named parameters, IGNORE NULLS, {fn ...} escapes and attribute access (f(x).y)
            Function copy = new Function()
                    .withName(name.getFirst())
                    .withParameters(function.getParameters())
                    .withDistinct(function.isDistinct())
                    .withAllColumns(function.isAllColumns());
            requireOnlyAllowedParts(function, copy);

            if (function.getParameters() != null) {
                for (Expression parameter : function.getParameters()) {
                    if (parameter instanceof AllColumns star && !(star instanceof AllTableColumns)
                            && star.toString().equals("*") && name.getFirst().equalsIgnoreCase("count")) {
                        continue;
                    }
                    expression(parameter, depth);
                }
            }
        }

        // ---------- Names ----------

        private void column(Column column) {
            String name = column.getColumnName();
            if (name == null || !IDENTIFIER.matcher(name).matches()
                    || column.getArrayConstructor() != null || column.getCommentText() != null) {
                throw reject(Reason.DISALLOWED_IDENTIFIER);
            }
            // The parser reads a bare true/false as a column; PostgreSQL reads it as a boolean literal
            String lower = name.toLowerCase(Locale.ROOT);
            if (!lower.equals("true") && !lower.equals("false")) {
                referencedColumns.add(lower);
            }
            if (column.getTable() != null && column.getTable().getName() != null) {
                qualifier(column.getTable());
            }
        }

        // The "t" in t.symbol or t.*: a single plain name (a view or a table alias), never schema-qualified
        private static void qualifier(Table table) {
            if (table.getNameParts().size() != 1 || !IDENTIFIER.matcher(table.getName()).matches()) {
                throw reject(Reason.DISALLOWED_IDENTIFIER);
            }
        }

        private void columnAlias(Alias alias) {
            if (alias != null) {
                columnAliases.add(checkedAliasName(alias));
            }
        }

        private static void tableAlias(Alias alias) {
            if (alias != null) {
                checkedAliasName(alias);
            }
        }

        // A plain identifier, not a special value name, and no column list (AS t(a, b))
        private static String checkedAliasName(Alias alias) {
            String name = alias.getName();
            if (name == null || !IDENTIFIER.matcher(name).matches() || isNotEmpty(alias.getAliasColumns())
                    || SPECIAL_VALUE_NAMES.contains(name.toLowerCase(Locale.ROOT))) {
                throw reject(Reason.DISALLOWED_IDENTIFIER);
            }
            return name.toLowerCase(Locale.ROOT);
        }

        // ---------- Rebuild-and-compare ----------

        private static void requireOnlyAllowedParts(Object original, Object rebuilt) {
            if (!original.toString().equals(rebuilt.toString())) {
                throw reject(Reason.DISALLOWED_CONSTRUCT);
            }
        }

        private static boolean isNotEmpty(Collection<?> collection) {
            return collection != null && !collection.isEmpty();
        }
    }
}
