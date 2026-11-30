import { randomBytes } from 'crypto';
import { OjpClient, OjpConnectionError, OjpSqlError, withOjpClient } from '../src';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_COCKROACHDB_TESTS === 'true';
const connections = readConnectionFixtures('cockroachdb_connections.csv', process.env.OJP_TEST_COCKROACHDB_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';

(enabled ? describe : describe.skip).each(connections)(
  'CockroachDB L1 for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const url = ojpUrl(endpoint, jdbcUrl);
    const options = { user, password: process.env.OJP_TEST_PASSWORD ?? fixturePassword };

    it('executes parameterized CRUD, reports SQL errors, and returns empty results', async () => {
      const client = new OjpClient(url, options);
      const table = `ojp_node_cr_l1_${randomBytes(6).toString('hex')}`;
      await client.connect();
      try {
        await expect(client.connect()).rejects.toBeInstanceOf(OjpConnectionError);
        const statement = client.createStatement();
        try {
          await statement.executeUpdate(`CREATE TABLE ${table} (id INT4 PRIMARY KEY, label STRING NOT NULL)`);
          try {
            expect(await statement.executeUpdate(
              `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'before'],
            )).toBe(1);
            expect((await statement.executeQuery(`SELECT id, label FROM ${table} WHERE id = ?`, [1])).rows)
              .toEqual([{ id: 1, label: 'before' }]);
            expect(await statement.executeUpdate(
              `UPDATE ${table} SET label = ? WHERE id = ?`, ['after', 1],
            )).toBe(1);
            expect((await statement.executeQuery(`SELECT label FROM ${table} WHERE id = ?`, [1])).rows)
              .toEqual([{ label: 'after' }]);
            await expect(statement.executeUpdate(
              `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'duplicate'],
            )).rejects.toMatchObject({ name: 'OjpSqlError', sqlState: '23505' });
            await expect(statement.executeQuery('THIS IS NOT VALID SQL')).rejects.toBeInstanceOf(OjpSqlError);
            expect(await statement.executeUpdate(`DELETE FROM ${table} WHERE id = ?`, [1])).toBe(1);
            const empty = await statement.executeQuery(`SELECT id, label FROM ${table} WHERE id = ?`, [1]);
            expect(empty.rows).toEqual([]);
            expect(empty.columns).toEqual(['id', 'label']);
          } finally {
            await statement.executeUpdate(`DROP TABLE IF EXISTS ${table}`);
          }
        } finally {
          await statement.close();
        }
      } finally {
        await client.close();
      }
    }, 60_000);

    it('closes the session and prevents use of the closed client', async () => {
      const client = new OjpClient(url, options);
      const session = await client.connect();
      expect(session.sessionStatus).toBe('SESSION_ACTIVE');
      await expect(client.executeQuery('SELECT CAST(1 AS INT4) AS value'))
        .resolves.toMatchObject({ rows: [{ value: 1 }] });
      await client.close();
      await expect(client.executeQuery('SELECT 1')).rejects.toBeInstanceOf(OjpConnectionError);
      await expect(client.connect()).rejects.toBeInstanceOf(OjpConnectionError);
      await expect(client.close()).resolves.toBeUndefined();
    }, 60_000);

    it('creates a fresh scoped client and propagates session state without caller plumbing', async () => {
      const clients: OjpClient[] = [];
      const run = (value: number) => withOjpClient(url, async (client) => {
        clients.push(client);
        return client.executeQuery('SELECT CAST(? AS INT4) AS value', [value]);
      }, options);
      expect((await run(1)).rows).toEqual([{ value: 1 }]);
      expect((await run(2)).rows).toEqual([{ value: 2 }]);
      expect(clients).toHaveLength(2);
      expect(clients[0]).not.toBe(clients[1]);
      await expect(clients[0].executeQuery('SELECT 1')).rejects.toBeInstanceOf(OjpConnectionError);
      await expect(clients[1].executeQuery('SELECT 1')).rejects.toBeInstanceOf(OjpConnectionError);
    }, 60_000);

    it('closes the scoped client if its callback fails', async () => {
      const failure = new Error('operation failed');
      let client: OjpClient | undefined;
      await expect(withOjpClient(url, async (scoped) => {
        client = scoped;
        throw failure;
      }, options)).rejects.toBe(failure);
      expect(client).toBeDefined();
      await expect(client!.executeQuery('SELECT 1')).rejects.toBeInstanceOf(OjpConnectionError);
    }, 60_000);
  },
);
