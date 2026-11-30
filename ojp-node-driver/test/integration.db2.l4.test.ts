import { randomBytes } from 'crypto';
import { OjpClient, TransactionIsolation, TransactionIsolationLevel } from '../src';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_TESTS === 'true';
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';

(enabled ? describe : describe.skip).each(connections)(
  'DB2 transactions for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const url = ojpUrl(endpoint, jdbcUrl);
    const options = { user, password: process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword };
    const table = `ojp_node_tx_${randomBytes(6).toString('hex')}`;
    let client: OjpClient;
    let created = false;

    beforeAll(async () => {
      client = new OjpClient(url, options);
      await client.connect();
      await client.executeUpdate(`CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(100) NOT NULL)`);
      created = true;
    }, 60_000);

    afterEach(async () => {
      if (client && created) {
        if (!client.getAutoCommit()) {
          await client.rollback();
        }
        await client.executeUpdate(`DELETE FROM ${table}`);
      }
    }, 60_000);

    afterAll(async () => {
      if (client) {
        try {
          if (created) {
            await client.executeUpdate(`DROP TABLE ${table}`);
          }
        } finally {
          await client.close();
        }
      }
    }, 60_000);

    const readFromFreshSession = async (): Promise<Record<string, unknown>[]> => {
      const verifier = new OjpClient(url, options);
      await verifier.connect();
      try {
        return (await verifier.executeQuery(`SELECT id, label FROM ${table} ORDER BY id`)).rows;
      } finally {
        await verifier.close();
      }
    };

    it('persists committed changes and discards rolled-back changes in a fresh session', async () => {
      expect(client.getAutoCommit()).toBe(true);
      await client.startTransaction();
      expect(client.getAutoCommit()).toBe(false);
      await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'committed']);
      await client.commit();
      expect(client.getAutoCommit()).toBe(true);

      await client.startTransaction();
      await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [2, 'rolled back']);
      await client.rollback();
      expect(client.getAutoCommit()).toBe(true);
      await expect(readFromFreshSession()).resolves.toEqual([{ ID: 1, LABEL: 'committed' }]);
    }, 60_000);

    it('commits successful callbacks and rolls back failed callbacks', async () => {
      const failure = new Error('transaction callback failed');
      await expect(client.withTransaction(async (connection) => {
        await connection.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'committed']);
        return 'done';
      })).resolves.toBe('done');
      await expect(client.withTransaction(async (connection) => {
        await connection.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [2, 'rolled back']);
        throw failure;
      })).rejects.toBe(failure);
      expect(client.getAutoCommit()).toBe(true);
      await expect(readFromFreshSession()).resolves.toEqual([{ ID: 1, LABEL: 'committed' }]);
    }, 60_000);

    it('changes and restores transaction isolation', async () => {
      const original = await client.getTransactionIsolation();
      try {
        await client.setTransactionIsolation(TransactionIsolation.REPEATABLE_READ);
        await expect(client.getTransactionIsolation()).resolves.toBe(TransactionIsolation.REPEATABLE_READ);
      } finally {
        await client.setTransactionIsolation(original as TransactionIsolationLevel);
      }
      await expect(client.getTransactionIsolation()).resolves.toBe(original);
    }, 60_000);

    it('rolls back to a named savepoint and commits the earlier work', async () => {
      await client.startTransaction();
      await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'before']);
      const savepoint = await client.setSavepoint('partial_rollback');
      await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [2, 'after']);
      await client.rollback(savepoint);
      await client.commit();
      await expect(readFromFreshSession()).resolves.toEqual([{ ID: 1, LABEL: 'before' }]);
      await expect(client.rollback(savepoint)).rejects.toThrow(/transaction|savepoint/i);
    }, 60_000);

    it('releases a savepoint without discarding changes', async () => {
      await client.startTransaction();
      await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'before']);
      const savepoint = await client.setSavepoint('release_point');
      await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [2, 'after']);
      await client.releaseSavepoint(savepoint);
      await expect(client.rollback(savepoint)).rejects.toThrow(/savepoint/i);
      await client.commit();
      await expect(readFromFreshSession()).resolves.toEqual([
        { ID: 1, LABEL: 'before' },
        { ID: 2, LABEL: 'after' },
      ]);
    }, 60_000);
  },
);
