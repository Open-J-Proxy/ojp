package org.openjproxy.grpc.server.action.session;

import com.openjproxy.grpc.DbName;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.ResultRow;
import com.openjproxy.grpc.SessionInfo;
import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.openjproxy.constants.CommonConstants;
import org.openjproxy.database.DatabaseUtils;
import org.openjproxy.grpc.ProtoConverter;
import org.openjproxy.grpc.dto.TypedValue;
import org.openjproxy.grpc.server.HydratedResultSetMetadata;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.lob.LobProcessor;
import org.openjproxy.grpc.server.resultset.ResultSetWrapper;
import org.openjproxy.grpc.server.statement.GeometryConverter;
import org.openjproxy.grpc.server.utils.DateTimeUtils;

import java.sql.Clob;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Utility class for processing JDBC {@link ResultSet}s and streaming query
 * results to gRPC clients.
 * <p>
 * Handles conversion of JDBC result set rows into the format expected by the
 * OpenJProxy gRPC API,
 * including special handling for LOBs (BLOBs, CLOBs), binary data, date/time
 * types, and database-specific
 * behaviors (e.g., row-by-row mode for SQL Server and DB2 when LOBs are
 * present).
 * </p>
 */
@Slf4j
public class ResultSetHelper {

    private static final String RESULT_SET_METADATA_ATTR_PREFIX = "rsMetadata|";
    private static final List<String> INPUT_STREAM_TYPES = Arrays.asList("RAW", "BINARY VARYING", "BYTEA");

    /**
     * Private constructor to prevent instantiation.
     * This class provides only static utility methods.
     */
    private ResultSetHelper() {
        // Empty constructor
    }

    /**
     * Processes a JDBC result set and streams its rows to the gRPC response
     * observer.
     * <p>
     * Iterates over all rows in the result set, converting column values according
     * to their SQL types.
     * Results are sent in blocks whose size is controlled by the
     * {@code ojp.resultset.rowsPerBlock} server configuration property
     * (default: {@value org.openjproxy.constants.CommonConstants#ROWS_PER_RESULT_SET_DATA_BLOCK}).
     * For SQL Server and DB2, when LOB columns are present, only one row is
     * sent per call to support
     * row-by-row fetching.
     * </p>
     *
     * @param context          the action context providing session and database
     *                         access
     * @param session          the session information for the current client
     * @param resultSetUUID    the unique identifier of the result set to process
     * @param responseObserver the gRPC stream observer to send results to
     * @throws SQLException if a database access error occurs while reading the
     *                      result set
     */
    public static void handleResultSet(ActionContext context, SessionInfo session, String resultSetUUID,
            StreamObserver<OpResult> responseObserver)
            throws SQLException {
        handleResultSet(context, session, resultSetUUID, responseObserver, Integer.MAX_VALUE, false, Context.current());
    }

    /**
     * Processes up to {@code maxRowsPerCall} rows and sends exactly one result block.
     * This overload is used by unary fetch RPCs, which must return one response per call.
     *
     * @param context          the action context providing session and database access
     * @param session          the session information for the current client
     * @param resultSetUUID    the unique identifier of the result set to process
     * @param responseObserver the gRPC observer to send the result block to
     * @param maxRowsPerCall   the maximum number of rows to include in this response
     * @throws SQLException if a database access error occurs while reading the result set
     */
    public static void handleResultSet(ActionContext context, SessionInfo session, String resultSetUUID,
            StreamObserver<OpResult> responseObserver, int maxRowsPerCall)
            throws SQLException {
        handleResultSet(context, session, resultSetUUID, responseObserver, maxRowsPerCall, true, Context.ROOT);
    }

    private static void handleResultSet(ActionContext context, SessionInfo session, String resultSetUUID,
            StreamObserver<OpResult> responseObserver, int maxRowsPerCall, boolean markLastBlock, Context rpcContext)
            throws SQLException {
        if (rpcContext.isCancelled()) {
            return;
        }
        var sessionManager = context.getSessionManager();

        ResultSet rs = sessionManager.getResultSet(session, resultSetUUID);
        ResultSetMetaData metadata = rs.getMetaData();
        int columnCount = metadata.getColumnCount();
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < columnCount; i++) {
            labels.add(metadata.getColumnName(i + 1));
        }

        List<ResultRow> results = new ArrayList<>();
        int row = 0;
        boolean justSent = false;
        boolean resultSetExhausted = false;
        var statement = rs.getStatement();
        DbName dbName;
        if (statement != null) {
            dbName = DatabaseUtils.resolveDbName(statement.getConnection().getMetaData().getURL());
        } else {
            dbName = context.getDbNameMap().get(session.getConnHash());
            if (dbName == null) {
                throw new SQLException("Cannot determine database type for result set without a statement");
            }
        }
        // Only used if result set contains LOBs in SQL Server and DB2 (if LOB's
        // present), so cursor is not read in advance,
        // every row has to be requested by the jdbc client.
        String resultSetMode = "";
        if (DbName.DB2.equals(dbName)
                && sessionManager.getAttr(session, RESULT_SET_METADATA_ATTR_PREFIX + resultSetUUID) == null) {
            collectResultSetMetadata(context, session, resultSetUUID, rs);
        }

        int[] columnTypes = null;
        String[] columnTypeNames = null;
        while (!rpcContext.isCancelled()) {
            if (!rs.next()) {
                resultSetExhausted = true;
                break;
            }
            justSent = false;
            row++;
            if (row == 1) {
                columnTypes = new int[columnCount];
                columnTypeNames = new String[columnCount];
            }
            ResultRow.Builder rowBuilder = ResultRow.newBuilder();
            for (int i = 0; i < columnCount; i++) {
                if (row == 1) {
                    columnTypes[i] = metadata.getColumnType(i + 1);
                    columnTypeNames[i] = metadata.getColumnTypeName(i + 1);
                }
                int colType = columnTypes[i];
                String colTypeName = columnTypeNames[i];
                Object currentValue = null;

                boolean isSQLOrDB2 = DbName.SQL_SERVER.equals(dbName) || DbName.DB2.equals(dbName);

                // Postgres uses type BYTEA which translates to type VARBINARY
                if (isSpatialType(colTypeName, dbName)) {
                    rowBuilder.addColumns(ProtoConverter.toParameterValue(readSpatial(rs, i + 1, colTypeName, dbName)));
                    continue;
                }
                if (isH2TextType(colTypeName, dbName)) {
                    String h2Type = colTypeName.toUpperCase(java.util.Locale.ROOT);
                    String typeName = h2Type.startsWith("INTERVAL") ? "interval" : h2Type.toLowerCase(java.util.Locale.ROOT);
                    rowBuilder.addColumns(ProtoConverter.toParameterValue(typedText(typeName, rs.getString(i + 1))));
                    continue;
                }
                if (isXmlType(colTypeName)) {
                    // Some drivers report XML columns with a type code other than Types.SQLXML
                    rowBuilder.addColumns(ProtoConverter.toParameterValue(typedText("xml", rs.getString(i + 1))));
                    continue;
                }
                switch (colType) {
                    case Types.OTHER: {
                        // PostgreSQL reports JSON and JSONB columns as Types.OTHER.
                        // getString() returns the JSON text without vendor wrapper objects. Other OTHER types
                        // (inet, hstore, ...) come back as vendor objects that ProtoConverter wraps in TypedValue.
                        if (isJsonType(colTypeName)) {
                            currentValue = typedText(colTypeName, rs.getString(i + 1));
                        } else {
                            currentValue = rs.getObject(i + 1);
                        }
                        break;
                    }
                    case Types.SQLXML: {
                        currentValue = typedText("xml", rs.getString(i + 1));
                        break;
                    }
                    case Types.VARBINARY: {
                        if (isSQLOrDB2) {
                            resultSetMode = CommonConstants.RESULT_SET_ROW_BY_ROW_MODE;
                        }
                        if ("BLOB".equalsIgnoreCase(colTypeName)) {
                            currentValue = LobProcessor.treatAsBlob(sessionManager, session, rs, i,
                                    context.getDbNameMap());
                        } else {
                            currentValue = LobProcessor.treatAsBinary(sessionManager, session, dbName, rs, i,
                                    INPUT_STREAM_TYPES);
                        }
                        break;
                    }
                    case Types.BLOB, Types.LONGVARBINARY: {
                        if (isSQLOrDB2) {
                            resultSetMode = CommonConstants.RESULT_SET_ROW_BY_ROW_MODE;
                        }
                        currentValue = LobProcessor.treatAsBlob(sessionManager, session, rs, i, context.getDbNameMap());
                        break;
                    }
                    case Types.CLOB, Types.LONGVARCHAR, Types.VARCHAR: {
                        boolean isMySqlTextLob = (DbName.MYSQL.equals(dbName) || DbName.MARIADB.equals(dbName))
                                && isTextLobType(colTypeName);
                        if (colType != Types.CLOB && !isMySqlTextLob) {
                            currentValue = isJsonType(colTypeName)
                                    ? typedText(colTypeName, rs.getString(i + 1))
                                    : rs.getObject(i + 1);
                            break;
                        }
                        if (isSQLOrDB2) {
                            resultSetMode = CommonConstants.RESULT_SET_ROW_BY_ROW_MODE;
                        }
                        Clob clob = rs.getClob(i + 1);
                        if (clob != null) {
                            String clobUUID = UUID.randomUUID().toString();
                            // CLOB needs to be prefixed as per it can be read in the JDBC driver by
                            // getString method and it would be valid to return just a UUID as string
                            currentValue = CommonConstants.OJP_CLOB_PREFIX + clobUUID;
                            sessionManager.registerLob(session, clob, clobUUID);
                        }
                        break;
                    }
                    case Types.ARRAY: {
                        java.sql.Array array = rs.getArray(i + 1);
                        if (array != null) {
                            String arrayUUID = UUID.randomUUID().toString();
                            context.getSessionManager().registerAttr(session, arrayUUID, array);
                            currentValue = arrayUUID;
                        }
                        break;
                    }
                    case Types.BINARY: {
                        if (isSQLOrDB2) {
                            resultSetMode = CommonConstants.RESULT_SET_ROW_BY_ROW_MODE;
                        }
                        currentValue = LobProcessor.treatAsBinary(sessionManager, session, dbName, rs, i,
                                INPUT_STREAM_TYPES);
                        break;
                    }
                    case Types.DATE: {
                        Date date = rs.getDate(i + 1);
                        if ("YEAR".equalsIgnoreCase(colTypeName)) {
                            currentValue = date.toLocalDate().getYear();
                        } else {
                            currentValue = date;
                        }
                        break;
                    }
                    case Types.TIMESTAMP: {
                        currentValue = rs.getTimestamp(i + 1);
                        break;
                    }
                    case Types.ROWID: {
                        currentValue = rs.getString(i + 1);
                        break;
                    }
                    default: {
                        if (DbName.ORACLE.equals(dbName) && "VECTOR".equalsIgnoreCase(colTypeName)) {
                            currentValue = typedText("vector", rs.getString(i + 1));
                            break;
                        }
                        if (DbName.ORACLE.equals(dbName) && (colType == -101 || colType == -102)) {
                            // oracle.sql.TIMESTAMPTZ/LTZ are vendor classes the protocol cannot carry
                            currentValue = rs.getObject(i + 1, java.time.OffsetDateTime.class);
                            break;
                        }
                        // Oracle 21c+ native JSON columns use a vendor-specific type code (not Types.OTHER).
                        // Detect them by column type name and use getString() to return plain JSON text.
                        if (isJsonType(colTypeName)) {
                            currentValue = typedText(colTypeName, rs.getString(i + 1));
                        } else {
                            currentValue = rs.getObject(i + 1);
                        }
                        // com.microsoft.sqlserver.jdbc.DateTimeOffset special case as per it does not
                        // implement any standar java.sql interface.
                        if ("datetimeoffset".equalsIgnoreCase(colTypeName) && colType == -155) {
                            currentValue = DateTimeUtils.extractOffsetDateTime(currentValue);
                        }
                        break;
                    }
                }
                rowBuilder.addColumns(ProtoConverter.toParameterValue(currentValue));
            }
            results.add(rowBuilder.build());

            if ((DbName.DB2.equals(dbName) || DbName.SQL_SERVER.equals(dbName))
                    && CommonConstants.RESULT_SET_ROW_BY_ROW_MODE.equalsIgnoreCase(resultSetMode)) {
                break;
            }

            if (row % context.getServerConfiguration().getResultsetRowsPerBlock() == 0) {
                if (rpcContext.isCancelled()) {
                    return;
                }
                justSent = true;
                // Enrich session with throttle data so the driver-side ClientThrottleManager
                // can update its reactive limit from each block, not just the connect response.
                SessionInfo enrichedSession = org.openjproxy.grpc.server.utils.SessionInfoUtils
                        .enrichWithThrottle(session, context);
                // Send a block of records
                responseObserver.onNext(ResultSetWrapper.wrapResults(enrichedSession, results, labels,
                        resultSetUUID, resultSetMode));
                labels = null; // Labels only included in the first block
                results = new ArrayList<>();
            }
            if (row >= maxRowsPerCall) {
                break;
            }
        }

        if (rpcContext.isCancelled()) {
            return;
        }
        if (!justSent) {
            // Send a block of remaining records
            SessionInfo enrichedSession = org.openjproxy.grpc.server.utils.SessionInfoUtils
                    .enrichWithThrottle(session, context);
            String resultSetFlag = resultSetMode;
            if (markLastBlock && resultSetExhausted) {
                resultSetFlag = resultSetMode.isEmpty()
                        ? CommonConstants.RESULT_SET_LAST_BLOCK_FLAG
                        : resultSetMode + "|" + CommonConstants.RESULT_SET_LAST_BLOCK_FLAG;
            }
            responseObserver.onNext(
                    ResultSetWrapper.wrapResults(enrichedSession, results, labels, resultSetUUID, resultSetFlag));
        }

        if (!rpcContext.isCancelled()) {
            responseObserver.onCompleted();
        }

    }

    /**
     * Updates the last activity time for the session to prevent premature cleanup.
     * <p>
     * This should be called at the beginning of any method that operates on a
     * session
     * to ensure the session is not evicted by idle timeout while processing.
     * </p>
     *
     * @param context     the action context providing session manager access
     * @param sessionInfo the session information; no-op if null or has empty
     *                    session UUID
     */
    public static void updateSessionActivity(ActionContext context, SessionInfo sessionInfo) {
        if (sessionInfo != null && !sessionInfo.getSessionUUID().isEmpty()) {
            context.getSessionManager().updateSessionActivity(sessionInfo);
        }
    }

    private static boolean isJsonType(String columnTypeName) {
        return "json".equalsIgnoreCase(columnTypeName) || "jsonb".equalsIgnoreCase(columnTypeName);
    }

    private static boolean isSpatialType(String columnTypeName, DbName dbName) {
        if (columnTypeName == null) {
            return false;
        }
        String name = columnTypeName.toUpperCase(java.util.Locale.ROOT);
        if (DbName.MYSQL.equals(dbName) || DbName.MARIADB.equals(dbName)) {
            return name.equals("GEOMETRY") || name.equals("POINT") || name.equals("LINESTRING")
                    || name.equals("POLYGON") || name.equals("MULTIPOINT") || name.equals("MULTILINESTRING")
                    || name.equals("MULTIPOLYGON") || name.equals("GEOMETRYCOLLECTION");
        }
        if (DbName.POSTGRES.equals(dbName)) {
            return name.equals("GEOMETRY") || name.equals("GEOGRAPHY");
        }
        return DbName.SQL_SERVER.equals(dbName) && (name.equals("GEOMETRY") || name.equals("GEOGRAPHY"));
    }

    private static TypedValue readSpatial(ResultSet rs, int column, String columnTypeName, DbName dbName)
            throws SQLException {
        boolean geography = "geography".equalsIgnoreCase(columnTypeName);
        if (DbName.POSTGRES.equals(dbName)) {
            String hex = rs.getString(column);
            return hex == null ? null : typedText(geography ? "geography" : "geometry",
                    GeometryConverter.postgisHexToText(hex));
        }
        byte[] bytes = rs.getBytes(column);
        if (bytes == null) {
            return null;
        }
        String text;
        if (DbName.SQL_SERVER.equals(dbName)) {
            ClassLoader loader = rs.unwrap(ResultSet.class).getClass().getClassLoader();
            text = GeometryConverter.sqlServerBytesToText(bytes, geography, loader);
        } else {
            text = GeometryConverter.mySqlBytesToText(bytes);
        }
        return typedText(geography ? "geography" : "geometry", text);
    }

    // H2 returns JTS and Interval objects from getObject, which the protocol cannot carry
    private static boolean isH2TextType(String columnTypeName, DbName dbName) {
        if (columnTypeName == null || !DbName.H2.equals(dbName)) {
            return false;
        }
        String name = columnTypeName.toUpperCase(java.util.Locale.ROOT);
        return name.equals("GEOMETRY") || name.equals("UUID") || name.startsWith("INTERVAL");
    }

    private static boolean isXmlType(String columnTypeName) {
        return "xml".equalsIgnoreCase(columnTypeName) || "xmltype".equalsIgnoreCase(columnTypeName);
    }

    private static TypedValue typedText(String typeName, String text) {
        return text == null ? null : TypedValue.ofText(typeName.toLowerCase(java.util.Locale.ROOT), text);
    }

    private static boolean isTextLobType(String columnTypeName) {
        return "TINYTEXT".equalsIgnoreCase(columnTypeName)
                || "TEXT".equalsIgnoreCase(columnTypeName)
                || "MEDIUMTEXT".equalsIgnoreCase(columnTypeName)
                || "LONGTEXT".equalsIgnoreCase(columnTypeName);
    }

    /**
     * Collects and registers result set metadata in the session for DB2 databases.
     * <p>
     * DB2 requires metadata to be collected before row iteration when LOBs may be
     * present,
     * since the cursor is not read in advance. The metadata is stored under a
     * session attribute
     * keyed by {@link #RESULT_SET_METADATA_ATTR_PREFIX} plus the result set UUID.
     * </p>
     *
     * @param context       the action context providing session manager access
     * @param session       the session to register the metadata in
     * @param resultSetUUID the unique identifier of the result set
     * @param rs            the JDBC result set whose metadata to collect
     */
    @SneakyThrows
    private static void collectResultSetMetadata(ActionContext context, SessionInfo session, String resultSetUUID,
            ResultSet rs) {
        context.getSessionManager().registerAttr(session, RESULT_SET_METADATA_ATTR_PREFIX +
                resultSetUUID, new HydratedResultSetMetadata(rs.getMetaData()));
    }
}
