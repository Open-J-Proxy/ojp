package org.openjproxy.grpc.server.extension;

import com.google.protobuf.ByteString;
import com.openjproxy.grpc.CallResourceRequest;
import com.openjproxy.grpc.CallType;
import com.openjproxy.grpc.ConnectionDetails;
import com.openjproxy.grpc.LobDataBlock;
import com.openjproxy.grpc.LobReference;
import com.openjproxy.grpc.LobType;
import com.openjproxy.grpc.OpResult;
import com.openjproxy.grpc.ParameterProto;
import com.openjproxy.grpc.ParameterTypeProto;
import com.openjproxy.grpc.ParameterValue;
import com.openjproxy.grpc.PropertyEntry;
import com.openjproxy.grpc.ReadLobRequest;
import com.openjproxy.grpc.ResourceType;
import com.openjproxy.grpc.ResultSetFetchRequest;
import com.openjproxy.grpc.SessionInfo;
import com.openjproxy.grpc.SqlErrorResponse;
import com.openjproxy.grpc.StatementRequest;
import com.openjproxy.grpc.StatementServiceGrpc;
import com.openjproxy.grpc.TargetCall;
import com.openjproxy.grpc.XaCommitRequest;
import com.openjproxy.grpc.XaEndRequest;
import com.openjproxy.grpc.XaPrepareRequest;
import com.openjproxy.grpc.XaRollbackRequest;
import com.openjproxy.grpc.XaStartRequest;
import com.openjproxy.grpc.XidProto;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjproxy.extension.OjpPlugin;
import org.openjproxy.constants.CommonConstants;
import org.openjproxy.grpc.server.CircuitBreakerRegistry;
import org.openjproxy.grpc.server.ServerConfiguration;
import org.openjproxy.grpc.server.SessionManagerImpl;
import org.openjproxy.grpc.server.StatementServiceImpl;
import org.openjproxy.grpc.server.action.ActionContext;
import org.openjproxy.grpc.server.utils.DriverLoader;

import javax.sql.XADataSource;
import javax.transaction.xa.XAResource;
import javax.tools.ToolProvider;
import java.lang.reflect.Field;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalPluginIntegrationTest {
    @TempDir
    Path directory;

    @Test
    void shouldLoadIndependentJarAndRewriteSqlOnRunningServer() throws Exception {
        buildExternalPlugin();

        ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        String previousPlugins = System.getProperty("ojp.plugins");
        String previousDatasources = System.getProperty("ojp.plugin.external-rewrite.datasources");
        String previousConfig = System.getProperty("ojp.plugin.external-rewrite.config");
        String previousRequestFailure = System.getProperty("ojp.plugin.external-rewrite.requestFailure");
        StatementServiceImpl service = null;
        Server server = null;
        ManagedChannel channel = null;
        URLClassLoader externalLoader = null;
        try {
            assertTrue(DriverLoader.loadDriversFromPath(directory.toString()));
            externalLoader = (URLClassLoader) Thread.currentThread().getContextClassLoader();
            System.setProperty("ojp.plugins", "external-rewrite");
            System.setProperty("ojp.plugin.external-rewrite.datasources", "production");
            System.setProperty("ojp.plugin.external-rewrite.requestFailure", "continue");
            Path events = directory.resolve("sessions.txt");
            Path transactionEvents = directory.resolve("transactions.txt");
            Path resultSetEvents = directory.resolve("resultsets.txt");
            System.setProperty("ojp.plugin.external-rewrite.config",
                    "events=" + events + ";transactionEvents=" + transactionEvents + ";resultSetEvents=" + resultSetEvents);
            ServerConfiguration config = new ServerConfiguration();
            service = new StatementServiceImpl(new SessionManagerImpl(),
                    new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), config.getCircuitBreakerThreshold()),
                    config, null);
            service.initializePlugins();
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            StatementServiceGrpc.StatementServiceBlockingStub client = StatementServiceGrpc.newBlockingStub(channel);
            SessionInfo connection = client.connect(ConnectionDetails.newBuilder()
                    .setUrl("jdbc:h2:mem:externalPlugin")
                    .setClientUUID("test-client")
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.datasource.name").setStringValue("production"))
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.connection.pool.enabled").setBoolValue(false))
                    .build());
            Iterator<OpResult> results = client.executeQuery(StatementRequest.newBuilder()
                    .setSession(connection).setSql("select 1").build());
            OpResult result = results.next();
            assertEquals(2, result.getQueryResult().getRows(0).getColumns(0).getIntValue());
            SessionInfo session = result.getSession();
            OpResult fallback = client.executeQuery(StatementRequest.newBuilder().setSession(session)
                    .setSql("select 12").build()).next();
            assertEquals(12, fallback.getQueryResult().getRows(0).getColumns(0).getIntValue());
            client.callResource(CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_RESULT_SET)
                    .setResourceUUID(fallback.getQueryResult().getResultSetUUID())
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CLOSE)).build());
            SessionInfo mismatched = session.toBuilder().setConnHash("unscoped-datasource").build();
            assertThrows(io.grpc.StatusRuntimeException.class, () -> client.executeQuery(
                    StatementRequest.newBuilder().setSession(mismatched).setSql("select 1").build()).next());
            String resultSetId = result.getQueryResult().getResultSetUUID();
            while (results.hasNext()) {
                results.next();
            }
            client.fetchNextRows(ResultSetFetchRequest.newBuilder().setSession(session)
                    .setResultSetUUID(resultSetId).setSize(1).build());
            client.callResource(CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_RESULT_SET).setResourceUUID(resultSetId)
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_NEXT)).build());
            CallResourceRequest close = CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_RESULT_SET).setResourceUUID(resultSetId)
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CLOSE)).build();
            client.callResource(close);
            client.callResource(close);
            String reflectiveId = client.callResource(CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_STATEMENT)
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_EXECUTE).setResourceName("Query")
                            .addParams(ParameterValue.newBuilder().setStringValue("select 9"))).build())
                    .getValues(0).getStringValue();
            CallResourceRequest next = CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_RESULT_SET).setResourceUUID(reflectiveId)
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_NEXT)).build();
            assertTrue(client.callResource(next).getValues(0).getBoolValue());
            assertEquals(false, client.callResource(next).getValues(0).getBoolValue());
            client.callResource(next);
            client.callResource(close.toBuilder().setResourceUUID(reflectiveId).build());
            session = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("create table T (ID integer primary key)").build()).getSession();
            session = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("create table BIN (DATA varbinary)").build()).getSession();
            session = client.startTransaction(session);
            ParameterProto parameter = ParameterProto.newBuilder().setIndex(1).setType(ParameterTypeProto.PT_INT)
                    .addValues(ParameterValue.newBuilder().setIntValue(7)).build();
            OpResult batch = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("insert into T values (?)").addParameters(parameter)
                    .addProperties(PropertyEntry.newBuilder().setKey(CommonConstants.PREPARED_STATEMENT_ADD_BATCH_FLAG)
                            .setBoolValue(true)).build());
            String preparedId = batch.getUuidValue();
            assertTrue(!preparedId.isBlank());
            StatementRequest mismatchedSql = StatementRequest.newBuilder().setSession(batch.getSession())
                    .setStatementUUID(preparedId).setSql("delete from T where ID = ?").addParameters(parameter).build();
            assertThrows(io.grpc.StatusRuntimeException.class, () -> client.executeUpdate(mismatchedSql));
            StatementRequest unknownStatement = mismatchedSql.toBuilder().setStatementUUID("unknown")
                    .setSql("insert into T values (?)").build();
            assertThrows(io.grpc.StatusRuntimeException.class, () -> client.executeUpdate(unknownStatement));
            OpResult inserted = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("insert into T values (?)").setStatementUUID(preparedId).addParameters(parameter).build());
            assertEquals(1, inserted.getIntValue());
            ParameterProto eighth = parameter.toBuilder().clearValues()
                    .addValues(ParameterValue.newBuilder().setIntValue(8)).build();
            OpResult generated = client.executeUpdate(StatementRequest.newBuilder().setSession(inserted.getSession())
                    .setSql("insert into T values (?)").addParameters(eighth)
                    .addProperties(PropertyEntry.newBuilder().setKey(CommonConstants.STATEMENT_AUTO_GENERATED_KEYS_KEY)
                            .setIntValue(java.sql.Statement.RETURN_GENERATED_KEYS)).build());
            assertTrue(!generated.getUuid().isBlank());
            ParameterProto ninth = parameter.toBuilder().clearValues()
                    .addValues(ParameterValue.newBuilder().setIntValue(9)).build();
            assertEquals(1, client.executeUpdate(StatementRequest.newBuilder().setSession(generated.getSession())
                    .setSql("insert into T values (?)").setStatementUUID(generated.getUuid())
                    .addParameters(ninth).build()).getIntValue());
            var reflectedPrepared = client.callResource(CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_PREPARED_STATEMENT)
                    .addProperties(PropertyEntry.newBuilder().setKey(CommonConstants.PREPARED_STATEMENT_SQL_KEY)
                            .setStringValue("insert into T values (?)"))
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_GET)
                            .setResourceName("ParameterMetaData")
                            .setNextCall(TargetCall.newBuilder().setCallType(CallType.CALL_GET)
                                    .setResourceName("ParameterCount"))).build());
            assertEquals(1, reflectedPrepared.getValues(0).getIntValue());
            ParameterProto tenth = parameter.toBuilder().clearValues()
                    .addValues(ParameterValue.newBuilder().setIntValue(10)).build();
            assertEquals(1, client.executeUpdate(StatementRequest.newBuilder().setSession(reflectedPrepared.getSession())
                    .setSql("insert into T values (?)").setStatementUUID(reflectedPrepared.getResourceUUID())
                    .addParameters(tenth).build()).getIntValue());
            CompletableFuture<LobReference> lobResult = new CompletableFuture<>();
            AtomicReference<LobReference> lobReference = new AtomicReference<>();
            StreamObserver<LobDataBlock> lobStream = StatementServiceGrpc.newStub(channel).createLob(
                    new StreamObserver<>() {
                        @Override
                        public void onNext(LobReference value) {
                            lobReference.set(value);
                        }

                        @Override
                        public void onError(Throwable error) {
                            lobResult.completeExceptionally(error);
                        }

                        @Override
                        public void onCompleted() {
                            lobResult.complete(lobReference.get());
                        }
                    });
            lobStream.onNext(LobDataBlock.newBuilder().setSession(session).setLobType(LobType.LT_BINARY_STREAM)
                    .setData(ByteString.copyFromUtf8("test"))
                    .addMetadata(PropertyEntry.newBuilder()
                            .setKey(Integer.toString(CommonConstants.PREPARED_STATEMENT_BINARY_STREAM_SQL))
                            .setStringValue("insert into BIN values (?)"))
                    .addMetadata(PropertyEntry.newBuilder()
                            .setKey(Integer.toString(CommonConstants.PREPARED_STATEMENT_BINARY_STREAM_INDEX))
                            .setIntValue(1)).build());
            lobStream.onCompleted();
            LobReference streamed = lobResult.get(10, TimeUnit.SECONDS);
            assertTrue(!streamed.getStmtUUID().isBlank());
            assertEquals(1, client.executeUpdate(StatementRequest.newBuilder().setSession(streamed.getSession())
                    .setSql("insert into BIN values (?)").setStatementUUID(streamed.getStmtUUID()).build()).getIntValue());
            OpResult binary = client.executeQuery(StatementRequest.newBuilder().setSession(streamed.getSession())
                    .setSql("select DATA from BIN").build()).next();
            assertEquals(ByteString.copyFromUtf8("test"), binary.getQueryResult().getRows(0).getColumns(0).getBytesValue());
            result = client.executeQuery(StatementRequest.newBuilder().setSession(inserted.getSession())
                    .setSql("select count(*) from T where ID = ?").addParameters(parameter).build()).next();
            assertEquals(1L, result.getQueryResult().getRows(0).getColumns(0).getLongValue());
            session = client.rollbackTransaction(result.getSession());
            awaitEvents(transactionEvents, Set.of("BEGIN|production|" + session.getSessionUUID() + "|true",
                    "ROLLBACK|production|" + session.getSessionUUID() + "|true"));
            result = client.executeQuery(StatementRequest.newBuilder().setSession(session)
                    .setSql("select count(*) from T").build()).next();
            assertEquals(0L, result.getQueryResult().getRows(0).getColumns(0).getLongValue());
            session = result.getSession();
            OpResult update = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("insert into T values (7)").build());
            assertEquals(1, update.getIntValue());
            update = client.executeUpdate(StatementRequest.newBuilder().setSession(update.getSession())
                    .setSql("update T set ID = 8 where ID = 7").build());
            assertEquals(1, update.getIntValue());
            update = client.executeUpdate(StatementRequest.newBuilder().setSession(update.getSession())
                    .setSql("delete from T where ID = 8").build());
            assertEquals(1, update.getIntValue());
            client.terminateSession(update.getSession());
            String eventSuffix = "|production|" + session.getSessionUUID() + "|" + resultSetId;
            assertEquals(List.of("REGISTERED" + eventSuffix, "EXHAUSTED" + eventSuffix,
                            "EXPLICIT_CLOSE_SUCCEEDED" + eventSuffix, "REMOVED" + eventSuffix),
                    Files.readAllLines(resultSetEvents).stream().filter(line -> line.endsWith(eventSuffix)).toList());
            String reflectiveSuffix = "|production|" + session.getSessionUUID() + "|" + reflectiveId;
            assertEquals(List.of("REGISTERED" + reflectiveSuffix, "EXHAUSTED" + reflectiveSuffix,
                            "EXPLICIT_CLOSE_SUCCEEDED" + reflectiveSuffix, "REMOVED" + reflectiveSuffix),
                    Files.readAllLines(resultSetEvents).stream().filter(line -> line.endsWith(reflectiveSuffix)).toList());
            assertEquals(java.util.List.of("CREATED|production|" + session.getSessionUUID() + "|false",
                            "REMOVED|production|" + session.getSessionUUID() + "|false"),
                    Files.readAllLines(events));
            SessionInfo xa = client.connect(ConnectionDetails.newBuilder()
                    .setUrl("jdbc:h2:mem:externalPluginXA")
                    .setClientUUID("xa-test-client").setIsXA(true)
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.datasource.name").setStringValue("production"))
                    .build());
            assertTrue(xa.getIsXA());
            XidProto xid = XidProto.newBuilder().setFormatId(1)
                    .setGlobalTransactionId(ByteString.copyFromUtf8("external-test"))
                    .setBranchQualifier(ByteString.copyFromUtf8("branch")).build();
            assertTrue(client.xaStart(XaStartRequest.newBuilder().setSession(xa).setXid(xid)
                    .setFlags(XAResource.TMNOFLAGS).build()).getSuccess());
            assertTrue(client.xaEnd(XaEndRequest.newBuilder().setSession(xa).setXid(xid)
                    .setFlags(XAResource.TMSUCCESS).build()).getSuccess());
            int prepared = client.xaPrepare(XaPrepareRequest.newBuilder().setSession(xa).setXid(xid).build()).getResult();
            assertTrue(prepared == XAResource.XA_OK || prepared == XAResource.XA_RDONLY);
            if (prepared == XAResource.XA_OK) {
                assertTrue(client.xaCommit(XaCommitRequest.newBuilder().setSession(xa).setXid(xid).build()).getSuccess());
            }
            assertThrows(io.grpc.StatusRuntimeException.class, () -> client.xaRollback(
                    XaRollbackRequest.newBuilder().setSession(xa).setXid(xid).build()));
            Set<String> expected = new java.util.HashSet<>(Set.of(
                    "BEGIN|production|" + session.getSessionUUID() + "|true",
                    "ROLLBACK|production|" + session.getSessionUUID() + "|true",
                    "XA_START|production|" + xa.getSessionUUID() + "|true",
                    "XA_END|production|" + xa.getSessionUUID() + "|true",
                    "XA_PREPARE|production|" + xa.getSessionUUID() + "|true",
                    "XA_ROLLBACK|production|" + xa.getSessionUUID() + "|false"));
            if (prepared == XAResource.XA_OK) {
                expected.add("XA_COMMIT|production|" + xa.getSessionUUID() + "|true");
            }
            awaitEvents(transactionEvents, expected);
            client.terminateSession(xa);
            assertEquals(java.util.List.of("CREATED|production|" + session.getSessionUUID() + "|false",
                            "REMOVED|production|" + session.getSessionUUID() + "|false",
                            "CREATED|production|" + xa.getSessionUUID() + "|true",
                            "REMOVED|production|" + xa.getSessionUUID() + "|true"),
                    Files.readAllLines(events));
        } finally {
            if (channel != null) {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (server != null) {
                server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (service != null) {
                service.shutdown();
            }
            Thread.currentThread().setContextClassLoader(previousLoader);
            try {
                if (externalLoader != null) {
                    externalLoader.close();
                }
            } finally {
                if (previousPlugins == null) {
                    System.clearProperty("ojp.plugins");
                } else {
                    System.setProperty("ojp.plugins", previousPlugins);
                }
                if (previousDatasources == null) {
                    System.clearProperty("ojp.plugin.external-rewrite.datasources");
                } else {
                    System.setProperty("ojp.plugin.external-rewrite.datasources", previousDatasources);
                }
                if (previousConfig == null) {
                    System.clearProperty("ojp.plugin.external-rewrite.config");
                } else {
                    System.setProperty("ojp.plugin.external-rewrite.config", previousConfig);
                }
                if (previousRequestFailure == null) {
                    System.clearProperty("ojp.plugin.external-rewrite.requestFailure");
                } else {
                    System.setProperty("ojp.plugin.external-rewrite.requestFailure", previousRequestFailure);
                }
                if (service != null) {
                    closeTestPools(service);
                }
            }
        }

    }

    @Test
    void requiredInterceptionRejectsReflectiveBypassesButAllowsCleanup() throws Exception {
        buildExternalPlugin();
        String[] keys = {"ojp.plugins", "ojp.plugin.external-rewrite.datasources",
                "ojp.plugin.external-rewrite.config", "ojp.plugins.requireSqlInterception"};
        String[] previous = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            previous[i] = System.getProperty(keys[i]);
        }
        ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        URLClassLoader externalLoader = null;
        StatementServiceImpl service = null;
        Server server = null;
        ManagedChannel channel = null;
        try {
            assertTrue(DriverLoader.loadDriversFromPath(directory.toString()));
            externalLoader = (URLClassLoader) Thread.currentThread().getContextClassLoader();
            System.setProperty(keys[0], "external-rewrite");
            System.setProperty(keys[1], "production");
            System.setProperty(keys[2], "events=" + directory.resolve("sessions.txt")
                    + ";transactionEvents=" + directory.resolve("transactions.txt")
                    + ";resultSetEvents=" + directory.resolve("resultsets.txt"));
            System.setProperty(keys[3], "true");
            ServerConfiguration config = new ServerConfiguration();
            SessionManagerImpl sessionManager = new SessionManagerImpl();
            service = new StatementServiceImpl(sessionManager,
                    new CircuitBreakerRegistry(config.getCircuitBreakerTimeout(), 1),
                    config, null);
            service.initializePlugins();
            server = ServerBuilder.forPort(0).addService(service).build().start();
            channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            StatementServiceGrpc.StatementServiceBlockingStub client = StatementServiceGrpc.newBlockingStub(channel);
            SessionInfo connection = client.connect(ConnectionDetails.newBuilder()
                    .setUrl("jdbc:h2:mem:strictPlugin").setClientUUID("strict-client")
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.datasource.name").setStringValue("production"))
                    .build());
            Field contextField = StatementServiceImpl.class.getDeclaredField("actionContext");
            contextField.setAccessible(true);
            ActionContext actionContext = (ActionContext) contextField.get(service);
            var pool = (com.zaxxer.hikari.HikariDataSource) actionContext.getDatasourceMap().get(connection.getConnHash());
            StatusRuntimeException schemaMismatch = assertThrows(StatusRuntimeException.class, () -> client.executeQuery(
                    StatementRequest.newBuilder().setSession(connection).setSql("select 11").build()).next());
            assertEquals("0A000", schemaMismatch.getTrailers().get(
                    ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getSqlState());
            assertTrue(sessionManager.getAllSessions().isEmpty());
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            StatusRuntimeException updateMismatch = assertThrows(StatusRuntimeException.class, () -> client.executeUpdate(
                    StatementRequest.newBuilder().setSession(connection)
                            .setSql("create table guard_test (id integer)").build()));
            assertEquals("0A000", updateMismatch.getTrailers().get(
                    ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getSqlState());
            assertTrue(sessionManager.getAllSessions().isEmpty());
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            StatusRuntimeException batchMismatch = assertThrows(StatusRuntimeException.class, () -> client.executeUpdate(
                    StatementRequest.newBuilder().setSession(connection)
                            .setSql("create table guard_test (id integer)")
                            .addProperties(PropertyEntry.newBuilder().setKey(CommonConstants.PREPARED_STATEMENT_ADD_BATCH_FLAG)
                                    .setBoolValue(true)).build()));
            assertEquals("0A000", batchMismatch.getTrailers().get(
                    ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getSqlState());
            assertTrue(sessionManager.getAllSessions().isEmpty());
            assertEquals(0, pool.getHikariPoolMXBean().getActiveConnections());
            try (var db = java.sql.DriverManager.getConnection("jdbc:h2:mem:strictPlugin");
                 var tables = db.getMetaData().getTables(null, null, "GUARD_TEST", null)) {
                assertEquals(false, tables.next());
            }
            var registry = actionContext.getReadWriteDataSourceRegistry();
            var replica = org.mockito.Mockito.mock(javax.sql.DataSource.class);
            registry.registerPrimaryMapping(connection.getConnHash(), "guard-test-primary");
            registry.registerReplica("guard-test-primary", replica);
            try {
                StatusRuntimeException replicaMismatch = assertThrows(StatusRuntimeException.class, () -> client.executeQuery(
                        StatementRequest.newBuilder().setSession(connection).setSql("select 11").build()).next());
                assertTrue(replicaMismatch.getTrailers().get(
                        ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getReason().contains("replica"));
                assertTrue(sessionManager.getAllSessions().isEmpty());
                org.mockito.Mockito.verifyNoInteractions(replica);
            } finally {
                registry.clearReplicas("guard-test-primary");
                registry.removePrimaryMapping(connection.getConnHash());
            }
            OpResult result = client.executeQuery(StatementRequest.newBuilder()
                    .setSession(connection).setSql("select 1").build()).next();
            assertEquals(2, result.getQueryResult().getRows(0).getColumns(0).getIntValue());
            SessionInfo session = result.getSession();
            StatusRuntimeException existingMismatch = assertThrows(StatusRuntimeException.class, () -> client.executeQuery(
                    StatementRequest.newBuilder().setSession(result.getSession()).setSql("select 11").build()).next());
            assertEquals("0A000", existingMismatch.getTrailers().get(
                    ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getSqlState());
            assertTrue(sessionManager.getSession(session) != null);
            SessionInfo spoofed = session.toBuilder().setConnHash("unscoped").build();
            assertThrows(StatusRuntimeException.class, () -> client.executeQuery(
                    StatementRequest.newBuilder().setSession(spoofed).setSql("select 1").build()).next());
            String resultSetId = result.getQueryResult().getResultSetUUID();
            CallResourceRequest reflective = CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_STATEMENT)
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_EXECUTE).setResourceName("Query")
                            .addParams(ParameterValue.newBuilder().setStringValue("select 9"))).build();
            StatusRuntimeException blocked = assertThrows(StatusRuntimeException.class, () -> client.callResource(reflective));
            assertEquals("0A000", blocked.getTrailers().get(
                    ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getSqlState());
            CallResourceRequest close = CallResourceRequest.newBuilder().setSession(session)
                    .setResourceType(ResourceType.RES_RESULT_SET).setResourceUUID(resultSetId)
                    .setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CLOSE)).build();
            assertThrows(StatusRuntimeException.class, () -> client.callResource(close.toBuilder()
                    .setTarget(close.getTarget().toBuilder().setNextCall(reflective.getTarget())).build()));
            client.callResource(close);
            CompletableFuture<Throwable> binaryFailure = new CompletableFuture<>();
            StreamObserver<LobDataBlock> binaryStream = StatementServiceGrpc.newStub(channel).createLob(
                    new StreamObserver<>() {
                        public void onNext(LobReference value) {
                            binaryFailure.completeExceptionally(new AssertionError("Unexpected binary stream reference"));
                        }
                        public void onError(Throwable error) { binaryFailure.complete(error); }
                        public void onCompleted() {
                            binaryFailure.completeExceptionally(new AssertionError("Binary stream was accepted"));
                        }
                    });
            binaryStream.onNext(LobDataBlock.newBuilder().setSession(session).setLobType(LobType.LT_BINARY_STREAM)
                    .setData(ByteString.copyFromUtf8("test"))
                    .addMetadata(PropertyEntry.newBuilder()
                            .setKey(Integer.toString(CommonConstants.PREPARED_STATEMENT_BINARY_STREAM_SQL))
                            .setStringValue("select 1")).build());
            binaryStream.onCompleted();
            Throwable binaryError = binaryFailure.get(10, TimeUnit.SECONDS);
            assertTrue(binaryError instanceof StatusRuntimeException);
            assertEquals("0A000", ((StatusRuntimeException) binaryError).getTrailers().get(
                    ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getSqlState());
            assertTrue(sessionManager.getLobs(session).isEmpty());

            AtomicInteger terminalErrors = new AtomicInteger();
            AtomicInteger unexpectedResponses = new AtomicInteger();
            StreamObserver<LobDataBlock> directStream = service.createLob(new StreamObserver<>() {
                public void onNext(LobReference value) { unexpectedResponses.incrementAndGet(); }
                public void onError(Throwable error) { terminalErrors.incrementAndGet(); }
                public void onCompleted() { unexpectedResponses.incrementAndGet(); }
            });
            directStream.onNext(LobDataBlock.newBuilder().setSession(session).setLobType(LobType.LT_BINARY_STREAM).build());
            directStream.onNext(LobDataBlock.newBuilder().setSession(session).setLobType(LobType.LT_BLOB)
                    .setPosition(1).setData(ByteString.copyFromUtf8("ignored")).build());
            directStream.onCompleted();
            assertEquals(1, terminalErrors.get());
            assertEquals(0, unexpectedResponses.get());
            assertTrue(sessionManager.getLobs(session).isEmpty());

            session = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("create table T (ID integer)").build()).getSession();
            session = client.startTransaction(session);
            ParameterProto parameter = ParameterProto.newBuilder().setIndex(1).setType(ParameterTypeProto.PT_INT)
                    .addValues(ParameterValue.newBuilder().setIntValue(7)).build();
            OpResult batch = client.executeUpdate(StatementRequest.newBuilder().setSession(session)
                    .setSql("insert into T values (?)").addParameters(parameter)
                    .addProperties(PropertyEntry.newBuilder().setKey(CommonConstants.PREPARED_STATEMENT_ADD_BATCH_FLAG)
                            .setBoolValue(true)).build());
            assertTrue(!batch.getUuidValue().isBlank());
            CallResourceRequest.Builder cleanup = CallResourceRequest.newBuilder().setSession(batch.getSession())
                    .setResourceType(ResourceType.RES_PREPARED_STATEMENT).setResourceUUID(batch.getUuidValue());
            client.callResource(cleanup.setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CLEAR)
                    .setResourceName("Batch")).build());
            client.callResource(cleanup.setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CANCEL)).build());
            client.callResource(cleanup.setTarget(TargetCall.newBuilder().setCallType(CallType.CALL_CLOSE)).build());
            client.rollbackTransaction(batch.getSession());
            CompletableFuture<LobReference> blobResult = new CompletableFuture<>();
            AtomicReference<LobReference> blobReference = new AtomicReference<>();
            StreamObserver<LobDataBlock> blobStream = StatementServiceGrpc.newStub(channel).createLob(
                    new StreamObserver<>() {
                        public void onNext(LobReference value) { blobReference.set(value); }
                        public void onError(Throwable error) { blobResult.completeExceptionally(error); }
                        public void onCompleted() { blobResult.complete(blobReference.get()); }
                    });
            blobStream.onNext(LobDataBlock.newBuilder().setSession(batch.getSession()).setLobType(LobType.LT_BLOB)
                    .setPosition(1).setData(ByteString.copyFromUtf8("test")).build());
            blobStream.onCompleted();
            LobReference blob = blobResult.get(10, TimeUnit.SECONDS);
            assertEquals(ByteString.copyFromUtf8("test"), client.readLob(ReadLobRequest.newBuilder()
                    .setLobReference(blob).setPosition(1).setLength(4).build()).next().getData());
            client.terminateSession(batch.getSession());

            SessionInfo unscoped = client.connect(ConnectionDetails.newBuilder()
                    .setUrl("jdbc:h2:mem:unscopedStrictPlugin").setClientUUID("unscoped-client")
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.datasource.name").setStringValue("other"))
                    .build());
            StatusRuntimeException missing = assertThrows(StatusRuntimeException.class, () -> client.executeQuery(
                    StatementRequest.newBuilder().setSession(unscoped).setSql("select 1").build()).next());
            assertEquals("42000", missing.getTrailers().get(
                    ProtoUtils.keyForProto(SqlErrorResponse.getDefaultInstance())).getSqlState());
            assertThrows(StatusRuntimeException.class, () -> client.executeUpdate(
                    StatementRequest.newBuilder().setSession(unscoped).setSql("create table forbidden (id int)").build()));
            SessionInfo xa = client.connect(ConnectionDetails.newBuilder()
                    .setUrl("jdbc:h2:mem:strictPluginXA").setClientUUID("strict-xa").setIsXA(true)
                    .addProperties(PropertyEntry.newBuilder().setKey("ojp.datasource.name").setStringValue("production"))
                    .build());
            XidProto xid = XidProto.newBuilder().setFormatId(1)
                    .setGlobalTransactionId(ByteString.copyFromUtf8("strict-test"))
                    .setBranchQualifier(ByteString.copyFromUtf8("branch")).build();
            assertTrue(client.xaStart(XaStartRequest.newBuilder().setSession(xa).setXid(xid)
                    .setFlags(XAResource.TMNOFLAGS).build()).getSuccess());
            assertTrue(client.xaEnd(XaEndRequest.newBuilder().setSession(xa).setXid(xid)
                    .setFlags(XAResource.TMFAIL).build()).getSuccess());
            assertTrue(client.xaRollback(XaRollbackRequest.newBuilder().setSession(xa).setXid(xid)
                    .build()).getSuccess());
            client.terminateSession(xa);
        } finally {
            if (channel != null) {
                channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (server != null) {
                server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            if (service != null) {
                service.shutdown();
            }
            Thread.currentThread().setContextClassLoader(previousLoader);
            try {
                if (externalLoader != null) {
                    externalLoader.close();
                }
            } finally {
                for (int i = 0; i < keys.length; i++) {
                    if (previous[i] == null) {
                        System.clearProperty(keys[i]);
                    } else {
                        System.setProperty(keys[i], previous[i]);
                    }
                }
                if (service != null) {
                    closeTestPools(service);
                }
            }
        }
    }

    private void buildExternalPlugin() throws Exception {
        Path classes = Files.createDirectory(directory.resolve("classes"));
        Path source = Path.of(getClass().getResource("/extension/ExternalRewritePlugin.java").toURI());
        Path api = Path.of(OjpPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        int compileResult = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-classpath", api.toString(), "-d", classes.toString(), source.toString());
        assertEquals(0, compileResult, "Plugin must compile with only the extension API");
        try (JarOutputStream output = new JarOutputStream(
                Files.newOutputStream(directory.resolve("external-plugin.jar")))) {
            output.putNextEntry(new JarEntry("external/ExternalRewritePlugin.class"));
            Files.copy(classes.resolve("external/ExternalRewritePlugin.class"), output);
            output.closeEntry();
            output.putNextEntry(new JarEntry("META-INF/services/org.openjproxy.extension.OjpPlugin"));
            output.write("external.ExternalRewritePlugin\n".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
    }

    private static void awaitEvents(Path file, Set<String> expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        List<String> events = List.of();
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                events = Files.readAllLines(file);
                if (events.size() == expected.size() && Set.copyOf(events).equals(expected)) {
                    return;
                }
            }
            Thread.sleep(10);
        }
        assertEquals(expected, Set.copyOf(events));
        assertEquals(expected.size(), events.size());
    }

    private static void closeTestPools(StatementServiceImpl service) throws Exception {
        Field field = StatementServiceImpl.class.getDeclaredField("actionContext");
        field.setAccessible(true);
        ActionContext context = (ActionContext) field.get(service);
        Exception failure = null;
        for (var registry : context.getXaRegistries().values()) {
            try {
                context.getXaPoolProvider().closeXADataSource((XADataSource) registry.getPooledXADataSource());
            } catch (Exception exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        for (var source : context.getDatasourceMap().values()) {
            if (source instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception exception) {
                    if (failure == null) {
                        failure = exception;
                    } else {
                        failure.addSuppressed(exception);
                    }
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
