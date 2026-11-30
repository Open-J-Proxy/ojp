import { execFileSync } from 'node:child_process';
import * as net from 'node:net';
import { randomBytes } from 'crypto';
import { OjpClient, OjpConnectionError, OjpSqlError } from '../src';
import { resetPoolCacheForTests } from '../src/client/OjpClient';
import { resetEndpointHealthForTests } from '../src/client/endpointHealth';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_MULTINODE_TESTS === 'true';
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const containers = (process.env.OJP_TEST_NODE_CONTAINERS ?? '').split(',').filter(Boolean);
const ports = (process.env.OJP_TEST_NODE_PORTS ?? '1059,1060').split(',').map(Number);
if (enabled && (containers.length !== 2 || ports.length !== 2
    || new Set(containers).size !== 2 || new Set(ports).size !== 2
    || containers.some((name) => !/^[a-zA-Z0-9][a-zA-Z0-9_.-]*$/.test(name))
    || ports.some((port) => !Number.isInteger(port) || port < 1 || port > 65535))) {
  throw new Error('DB2 multinode tests require two distinct OJP test containers and valid TCP ports');
}
const nodes = containers.map((container, index) => ({ container, port: ports[index] }));

(enabled ? describe : describe.skip).each(connections)(
  'DB2 multinode for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const options = {
      user, password: process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword,
      healthCheckIntervalMs: 0, failoverRetryDelayMs: 0, callTimeoutMs: 8_000,
    };
    const clusterUrl = ojpUrl(nodes.map(({ port }) => `localhost:${port}`).join(','), jdbcUrl);
    const stopped = new Set<string>();
    const connect = async (url = clusterUrl, strategy?: 'least-connections' | 'round-robin') => {
      const client = new OjpClient(url, { ...options, loadBalancingStrategy: strategy });
      await client.connect();
      return client;
    };

    beforeEach(() => {
      resetPoolCacheForTests();
      resetEndpointHealthForTests();
    });

    afterEach(async () => {
      for (const node of nodes) {
        if (stopped.has(node.container)) {
          execFileSync('docker', ['start', node.container], { stdio: 'ignore' });
          await waitForPort(node.port, true, 60_000);
          stopped.delete(node.container);
        }
      }
      resetPoolCacheForTests();
      resetEndpointHealthForTests();
    }, 90_000);

    it('distributes fresh sessions and keeps SQL errors on the selected endpoint', async () => {
      const selected = new Set<number>();
      for (let index = 0; index < nodes.length * 2; index++) {
        const client = await connect(clusterUrl, 'round-robin');
        try {
          const port = client.boundEndpoint!.port;
          selected.add(port);
          await expect(client.executeQuery('THIS IS NOT VALID SQL')).rejects.toBeInstanceOf(OjpSqlError);
          await expect(client.executeQuery('SELECT 1 AS "VALUE" FROM SYSIBM.SYSDUMMY1'))
            .resolves.toMatchObject({ rows: [{ VALUE: 1 }] });
          expect(client.boundEndpoint?.port).toBe(port);
        } finally {
          await client.close();
        }
      }
      expect(selected).toEqual(new Set(ports));
    }, 90_000);

    it('fails a bound temporary-table session instead of rerouting when its server stops', async () => {
      const client = await connect();
      const node = nodes.find(({ port }) => port === client.boundEndpoint?.port)!;
      const other = nodes.find(({ port }) => port !== node.port)!;
      const table = `SESSION.ojp_node_aff_${randomBytes(6).toString('hex')}`;
      try {
        await client.startTransaction();
        await client.executeUpdate(
          `DECLARE GLOBAL TEMPORARY TABLE ${table} (id INTEGER NOT NULL) ON COMMIT PRESERVE ROWS NOT LOGGED`,
        );
        await client.executeUpdate(`INSERT INTO ${table} VALUES (1)`);
        await client.commit();
        await expect(client.executeQuery(`SELECT id FROM ${table}`))
          .resolves.toMatchObject({ rows: [{ ID: 1 }] });
        execFileSync('docker', ['kill', node.container], { stdio: 'ignore' });
        stopped.add(node.container);
        await waitForPort(node.port, false, 5_000);
        await expect(client.executeQuery(`SELECT id FROM ${table}`)).rejects.toBeInstanceOf(OjpConnectionError);
        expect(client.boundEndpoint?.port).toBe(node.port);
        const verifier = await connect(ojpUrl(`localhost:${other.port}`, jdbcUrl));
        try {
          await expect(verifier.executeQuery('SELECT 1 AS "VALUE" FROM SYSIBM.SYSDUMMY1'))
            .resolves.toMatchObject({ rows: [{ VALUE: 1 }] });
        } finally {
          await verifier.close();
        }
      } finally {
        await client.close().catch(() => undefined);
      }
    }, 90_000);

    it('fails over an independent operation and uses the restarted server again', async () => {
      const table = `ojp_node_fail_${randomBytes(6).toString('hex')}`;
      const setup = await connect();
      try {
        await setup.executeUpdate(`CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY)`);
      } finally {
        await setup.close();
      }
      let client: OjpClient | undefined;
      let node: typeof nodes[number] | undefined;
      try {
        client = await connect();
        node = nodes.find(({ port }) => port === client!.boundEndpoint?.port)!;
        execFileSync('docker', ['kill', node.container], { stdio: 'ignore' });
        stopped.add(node.container);
        await waitForPort(node.port, false, 5_000);
        expect(await client.executeUpdate(`INSERT INTO ${table} (id) VALUES (1)`)).toBe(1);
        expect(client.boundEndpoint?.port).not.toBe(node.port);
        await expect(client.executeQuery(`SELECT id FROM ${table}`))
          .resolves.toMatchObject({ rows: [{ ID: 1 }] });
        execFileSync('docker', ['start', node.container], { stdio: 'ignore' });
        await waitForPort(node.port, true, 60_000);
        stopped.delete(node.container);
        const recovered = await connect(ojpUrl(`localhost:${node.port}`, jdbcUrl));
        try {
          await expect(recovered.executeQuery(`SELECT id FROM ${table}`))
            .resolves.toMatchObject({ rows: [{ ID: 1 }] });
        } finally {
          await recovered.close();
        }
      } finally {
        await client?.close().catch(() => undefined);
        if (node && stopped.has(node.container)) {
          execFileSync('docker', ['start', node.container], { stdio: 'ignore' });
          await waitForPort(node.port, true, 60_000);
          stopped.delete(node.container);
        }
        const cleanup = await connect(ojpUrl(`localhost:${nodes[0].port}`, jdbcUrl));
        try {
          await cleanup.executeUpdate(`DROP TABLE ${table}`);
        } finally {
          await cleanup.close();
        }
      }
    }, 120_000);
  },
);

async function waitForPort(port: number, open: boolean, timeoutMs: number): Promise<void> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const listening = await new Promise<boolean>((resolve) => {
      const socket = net.connect({ host: 'localhost', port }, () => {
        socket.end();
        resolve(true);
      });
      socket.on('error', () => resolve(false));
    });
    if (listening === open) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 200));
  }
  throw new Error(`Port ${port} did not ${open ? 'open' : 'close'} within ${timeoutMs}ms`);
}
