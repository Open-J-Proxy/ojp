/**
 * DB2 L10 certification over mutual TLS. Requires two dedicated OJP servers
 * configured to require trusted client certificates and sharing a DB2 database.
 */
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { readFileSync } from 'node:fs';
import * as net from 'node:net';
import { join } from 'node:path';
import { OjpClient, OjpConnectionError, OjpSqlError } from '../src';
import { resetPoolCacheForTests } from '../src/client/OjpClient';
import { resetEndpointHealthForTests } from '../src/client/endpointHealth';
import { OjpXADataSource } from '../src/xa/OjpXADataSource';
import { OjpXAResource } from '../src/xa/OjpXAResource';
import { Xid, xidEquals } from '../src/xa/xid';
import * as XA from '../src/xa/xaConstants';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_L10_TESTS === 'true';
const describeIfEnabled = enabled ? describe : describe.skip;
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const certDir = process.env.OJP_TEST_MTLS_CERT_DIR;
const endpoints = (process.env.OJP_TEST_DB2_L10_MTLS_ENDPOINTS ?? 'localhost:10591,localhost:10592')
  .split(',').map((endpoint) => endpoint.trim());
const endpointPorts = endpoints.map((endpoint) => Number(endpoint.slice(endpoint.lastIndexOf(':') + 1)));
const containers = (process.env.OJP_TEST_DB2_L10_MTLS_CONTAINERS ?? '').split(',').filter(Boolean);

if (enabled && (!certDir || endpoints.length < 2 || new Set(endpoints).size !== endpoints.length
    || containers.length !== endpoints.length || new Set(containers).size !== containers.length
    || endpoints.some((endpoint) => !/^localhost:\d+$/.test(endpoint))
    || endpointPorts.some((port) => !Number.isInteger(port) || port < 1 || port > 65535)
    || containers.some((name) => !/^[a-zA-Z0-9][a-zA-Z0-9_.-]*$/.test(name)))) {
  throw new Error('DB2 L10 requires a certificate directory and two distinct dedicated mTLS OJP servers');
}

const nodes = endpoints.map((endpoint, index) => ({
  endpoint,
  port: endpointPorts[index],
  container: containers[index],
}));

function tlsOptions(identity: 'trusted' | 'untrusted' | 'none') {
  if (!certDir) {
    throw new Error('OJP_TEST_MTLS_CERT_DIR is required for DB2 L10');
  }
  const options = { rootCert: readFileSync(join(certDir, 'server-cert.pem')) };
  if (identity === 'none') {
    return { tls: options };
  }
  const name = identity === 'trusted' ? 'client' : 'untrusted-client';
  return {
    tls: {
      ...options,
      privateKey: readFileSync(join(certDir, `${name}-key.pem`)),
      certChain: readFileSync(join(certDir, `${name}-cert.pem`)),
    },
  };
}

function newXid(): Xid {
  return {
    formatId: 0x4f4a50,
    globalTransactionId: randomBytes(16),
    branchQualifier: randomBytes(4),
  };
}

async function isRecovered(resource: OjpXAResource, xid: Xid): Promise<boolean> {
  try {
    return (await resource.recover(XA.TMSTARTRSCAN)).some((candidate) => xidEquals(candidate, xid));
  } finally {
    await resource.recover(XA.TMENDRSCAN);
  }
}

describeIfEnabled.each(connections)('OjpClient - DB2 L10 mTLS: %s', (jdbcUrl, user, fixturePassword) => {
  const password = process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword;
  const clusterUrl = ojpUrl(endpoints.join(','), jdbcUrl);
  const stoppedContainers = new Set<string>();

  const newClient = async (
    url = clusterUrl,
    identity: 'trusted' | 'untrusted' | 'none' = 'trusted',
    loadBalancingStrategy?: 'least-connections' | 'round-robin',
  ) => {
    const client = new OjpClient(url, {
      user,
      password,
      callTimeoutMs: 10_000,
      healthCheckIntervalMs: 0,
      failoverRetryDelayMs: 0,
      loadBalancingStrategy,
      ...tlsOptions(identity),
    });
    await client.connect();
    return client;
  };

  const withClient = async <T>(
    operation: (client: OjpClient) => Promise<T>,
    url = clusterUrl,
    identity: 'trusted' | 'untrusted' | 'none' = 'trusted',
  ): Promise<T> => {
    const client = await newClient(url, identity);
    try {
      return await operation(client);
    } finally {
      await client.close();
    }
  };

  const stopNode = async (port: number): Promise<void> => {
    const node = nodes.find((candidate) => candidate.port === port);
    if (!node) {
      throw new Error(`No dedicated DB2 mTLS OJP container maps to port ${port}`);
    }
    execFileSync('docker', ['kill', node.container], { stdio: 'ignore' });
    stoppedContainers.add(node.container);
    await waitForPortClosed(node.port);
  };

  const startStoppedNodes = async (): Promise<void> => {
    for (const node of nodes) {
      if (stoppedContainers.has(node.container)) {
        execFileSync('docker', ['start', node.container], { stdio: 'ignore' });
        await waitForPortOpen(node.port, 60_000);
        stoppedContainers.delete(node.container);
      }
    }
  };

  afterEach(async () => {
    await startStoppedNodes();
    resetPoolCacheForTests();
    resetEndpointHealthForTests();
  }, 90_000);

  it('authenticates to every endpoint and verifies DB2 errors, local transactions, and XA recovery outcomes', async () => {
    for (const endpoint of endpoints) {
      await withClient(async (client) => {
        await expect(client.executeQuery('SELECT 1 AS authenticated FROM SYSIBM.SYSDUMMY1'))
          .resolves.toMatchObject({ rows: [{ AUTHENTICATED: 1 }] });
      }, ojpUrl(endpoint, jdbcUrl));
    }

    const table = `ojp_node_db2_l10_${randomBytes(6).toString('hex')}`;
    await withClient((client) => client.executeUpdate(
      `CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(80) NOT NULL)`,
    ));

    try {
      const client = await newClient();
      const endpointBeforeSqlError = client.boundEndpoint?.port;
      try {
        await expect(client.executeQuery('SELECT * FROM OJP_NODE_DB2_L10_MISSING'))
          .rejects.toBeInstanceOf(OjpSqlError);
        await expect(client.executeQuery('SELECT * FROM OJP_NODE_DB2_L10_MISSING'))
          .rejects.toMatchObject({ sqlState: expect.stringMatching(/^42/) });
        expect(client.boundEndpoint?.port).toBe(endpointBeforeSqlError);
        await expect(client.executeQuery('SELECT 1 AS usable FROM SYSIBM.SYSDUMMY1'))
          .resolves.toMatchObject({ rows: [{ USABLE: 1 }] });

        await expect(client.withTransaction(async (connection) => {
          expect(await connection.executeUpdate(
            `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'local-commit'],
          )).toBe(1);
        })).resolves.toBeUndefined();
        await expect(client.withTransaction(async (connection) => {
          await connection.executeUpdate(
            `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [2, 'local-rollback'],
          );
          throw new Error('rollback expected');
        })).rejects.toThrow('rollback expected');
      } finally {
        await client.close();
      }

      const dataSource = new OjpXADataSource(clusterUrl, {
        user,
        password,
        healthCheckIntervalMs: 0,
        ...tlsOptions('trusted'),
      });
      const committedXid = newXid();
      const rolledBackXid = newXid();
      await dataSource.withXAConnection(async (connection) => {
        const resource = connection.getXAResource();
        const branch = connection.getConnection();
        const recoveryDataSource = new OjpXADataSource(
          ojpUrl(`localhost:${branch.boundEndpoint!.port}`, jdbcUrl),
          { user, password, healthCheckIntervalMs: 0, ...tlsOptions('trusted') },
        );
        let recovery: Awaited<ReturnType<typeof dataSource.getXAConnection>> | undefined;
        let currentXid: Xid | undefined;
        let active = false;
        let unresolved = false;
        try {
          recovery = await recoveryDataSource.getXAConnection();
          currentXid = committedXid;
          await resource.start(committedXid, XA.TMNOFLAGS);
          active = true;
          unresolved = true;
          expect(await branch.executeUpdate(
            `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [3, 'xa-commit'],
          )).toBe(1);
          await resource.end(committedXid, XA.TMSUCCESS);
          active = false;
          expect(await resource.prepare(committedXid)).toBe(XA.XA_OK);
          expect(await isRecovered(recovery.getXAResource(), committedXid)).toBe(true);
          await resource.commit(committedXid, false);
          unresolved = false;
          currentXid = undefined;

          currentXid = rolledBackXid;
          await resource.start(rolledBackXid, XA.TMNOFLAGS);
          active = true;
          unresolved = true;
          expect(await branch.executeUpdate(
            `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [4, 'xa-rollback'],
          )).toBe(1);
          await resource.end(rolledBackXid, XA.TMSUCCESS);
          active = false;
          await resource.rollback(rolledBackXid);
          unresolved = false;
          currentXid = undefined;
        } finally {
          if (currentXid) {
            if (active) {
              await resource.end(currentXid, XA.TMFAIL);
            }
            if (unresolved) {
              await resource.rollback(currentXid);
            }
          }
          await recovery?.close();
        }
      });

      await withClient(async (verification) => {
        const result = await verification.executeQuery(`SELECT id, label FROM ${table} ORDER BY id`);
        expect(result.rows).toEqual([
          { ID: 1, LABEL: 'local-commit' },
          { ID: 3, LABEL: 'xa-commit' },
        ]);
      });
    } finally {
      await withClient((client) => client.executeUpdate(`DROP TABLE ${table}`));
    }
  }, 180_000);

  it('fails over stateless work, redistributes sessions, and does not reroute DB2 session state', async () => {
    const table = `ojp_node_db2_l10_failover_${randomBytes(6).toString('hex')}`;
    await withClient((client) => client.executeUpdate(
      `CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(80) NOT NULL)`,
    ));

    try {
      const stateless = await newClient();
      const failedPort = stateless.boundEndpoint!.port;
      try {
        await stopNode(failedPort);
        await expect(stateless.executeUpdate(
          `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'recovered'],
        )).resolves.toBe(1);
        expect(stateless.boundEndpoint?.port).not.toBe(failedPort);
        await expect(stateless.executeQuery(`SELECT label FROM ${table} WHERE id = ?`, [1]))
          .resolves.toMatchObject({ rows: [{ LABEL: 'recovered' }] });
      } finally {
        await stateless.close().catch(() => undefined);
        await startStoppedNodes();
      }

      const selected = new Set<number>();
      for (let index = 0; index < nodes.length * 2; index++) {
        await withClient(async (client) => {
          selected.add(client.boundEndpoint!.port);
          await expect(client.executeQuery('SELECT 1 AS healthy FROM SYSIBM.SYSDUMMY1'))
            .resolves.toMatchObject({ rows: [{ HEALTHY: 1 }] });
        }, clusterUrl);
      }
      expect(selected).toEqual(new Set(nodes.map(({ port }) => port)));

      const sticky = await newClient();
      const stickyPort = sticky.boundEndpoint!.port;
      const tempTable = `SESSION.ojp_node_db2_l10_${randomBytes(6).toString('hex')}`;
      try {
        await sticky.startTransaction();
        await sticky.executeUpdate(
          `DECLARE GLOBAL TEMPORARY TABLE ${tempTable} (id INTEGER NOT NULL) `
          + 'ON COMMIT PRESERVE ROWS NOT LOGGED',
        );
        await sticky.executeUpdate(`INSERT INTO ${tempTable} VALUES (7)`);
        await sticky.commit();
        await expect(sticky.executeQuery(`SELECT id FROM ${tempTable}`))
          .resolves.toMatchObject({ rows: [{ ID: 7 }] });
        await stopNode(stickyPort);
        await expect(sticky.executeQuery(`SELECT id FROM ${tempTable}`))
          .rejects.toBeInstanceOf(OjpConnectionError);
        expect(sticky.boundEndpoint?.port).toBe(stickyPort);
      } finally {
        await sticky.close().catch((error: unknown) => {
          if (!(error instanceof OjpConnectionError)) throw error;
        });
      }
    } finally {
      await startStoppedNodes();
      await withClient((client) => client.executeUpdate(`DROP TABLE ${table}`));
    }
  }, 240_000);

  it('surfaces active XA branch loss without rerouting or replaying its work', async () => {
    const table = `ojp_node_db2_l10_xa_${randomBytes(6).toString('hex')}`;
    await withClient((client) => client.executeUpdate(
      `CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY)`,
    ));
    const dataSource = new OjpXADataSource(clusterUrl, {
      user,
      password,
      healthCheckIntervalMs: 0,
      ...tlsOptions('trusted'),
    });
    let connection: Awaited<ReturnType<typeof dataSource.getXAConnection>> | undefined;
    let xid: Xid | undefined;
    let boundPort: number | undefined;
    try {
      connection = await dataSource.getXAConnection();
      const client = connection.getConnection();
      const resource = connection.getXAResource();
      boundPort = client.boundEndpoint!.port;
      xid = newXid();
      await resource.start(xid, XA.TMNOFLAGS);
      await expect(client.executeUpdate(`INSERT INTO ${table} VALUES (1)`)).resolves.toBe(1);
      await stopNode(boundPort);
      await expect(resource.end(xid, XA.TMSUCCESS)).rejects.toMatchObject({
        name: 'OjpXaError',
        errorCode: XA.XAER_RMFAIL,
      });
      expect(client.boundEndpoint?.port).toBe(boundPort);
    } finally {
      await startStoppedNodes();
      await connection?.close().catch((error: unknown) => {
        if (!(error instanceof OjpConnectionError)) throw error;
      });
      await withClient(async (verification) => {
        await expect(verification.executeQuery(`SELECT id FROM ${table}`))
          .resolves.toMatchObject({ rows: [] });
        await verification.executeUpdate(`DROP TABLE ${table}`);
      });
    }
  }, 180_000);

  it('rejects clients that omit the required certificate', async () => {
    resetPoolCacheForTests();
    await expect(newClient(clusterUrl, 'none')).rejects.toBeInstanceOf(OjpConnectionError);
  }, 60_000);

  it('rejects client certificates that the server does not trust', async () => {
    resetPoolCacheForTests();
    await expect(newClient(clusterUrl, 'untrusted')).rejects.toBeInstanceOf(OjpConnectionError);
  }, 60_000);
});

async function waitForPortClosed(port: number): Promise<void> {
  const deadline = Date.now() + 5_000;
  while (Date.now() < deadline) {
    const open = await new Promise<boolean>((resolve) => {
      const socket = net.connect({ host: 'localhost', port }, () => {
        socket.end();
        resolve(true);
      });
      socket.on('error', () => resolve(false));
    });
    if (!open) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`Port ${port} is still open after stopping its OJP server`);
}

async function waitForPortOpen(port: number, timeoutMs: number): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const open = await new Promise<boolean>((resolve) => {
      const socket = net.connect({ host: 'localhost', port }, () => {
        socket.end();
        resolve(true);
      });
      socket.on('error', () => resolve(false));
    });
    if (open) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  throw new Error(`Port ${port} did not reopen within ${timeoutMs}ms`);
}
