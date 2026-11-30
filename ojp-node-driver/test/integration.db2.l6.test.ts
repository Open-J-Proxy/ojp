import { randomBytes } from 'crypto';
import { OjpClient } from '../src';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_TESTS === 'true';
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';

(enabled ? describe : describe.skip).each(connections)(
  'DB2 session affinity for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const url = ojpUrl(endpoint, jdbcUrl);
    const options = { user, password: process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword };

    it('preserves a declared temporary table across statements and commit', async () => {
      const client = new OjpClient(url, options);
      const table = `SESSION.ojp_node_aff_${randomBytes(6).toString('hex')}`;
      await client.connect();
      try {
        await client.startTransaction();
        await client.executeUpdate(
          `DECLARE GLOBAL TEMPORARY TABLE ${table} (id INTEGER NOT NULL, label VARCHAR(100)) `
          + 'ON COMMIT PRESERVE ROWS NOT LOGGED',
        );
        await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'first']);
        await client.executeUpdate(`INSERT INTO ${table} (id, label) VALUES (?, ?)`, [2, 'second']);
        await client.executeUpdate(`UPDATE ${table} SET label = ? WHERE id = ?`, ['updated', 2]);
        await client.commit();
        await expect(client.executeQuery(`SELECT id, label FROM ${table} ORDER BY id`)).resolves.toMatchObject({
          rows: [{ ID: 1, LABEL: 'first' }, { ID: 2, LABEL: 'updated' }],
        });
        await client.executeUpdate(`DROP TABLE ${table}`);
      } finally {
        try {
          if (!client.getAutoCommit()) {
            await client.rollback();
          }
        } finally {
          await client.close();
        }
      }
    }, 60_000);
  },
);
