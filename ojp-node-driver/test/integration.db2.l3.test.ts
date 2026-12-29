import { randomBytes } from 'crypto';
import { OjpClient } from '../src';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_TESTS === 'true';
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';
const totalRows = 301;

(enabled ? describe : describe.skip).each(connections)(
  'DB2 result sets for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const url = ojpUrl(endpoint, jdbcUrl);
    const options = { user, password: process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword };
    const table = `ojp_node_cursor_${randomBytes(6).toString('hex')}`;
    let client: OjpClient;
    let created = false;

    beforeAll(async () => {
      client = new OjpClient(url, options);
      await client.connect();
      await client.executeUpdate(`CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(100) NOT NULL)`);
      created = true;
      const insert = client.prepareStatement(`INSERT INTO ${table} (id, label) VALUES (?, ?)`);
      try {
        for (let id = 0; id < totalRows; id++) {
          await insert.addBatch([id, `row-${id}`]);
        }
        expect(await insert.executeBatch()).toEqual(Array(totalRows).fill(1));
      } finally {
        await insert.close();
      }
    }, 120_000);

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

    it('returns metadata for empty results and reports end of stream repeatedly', async () => {
      const result = await client.executeQuery(`SELECT id, label FROM ${table} WHERE id < 0`);
      expect(result.rows).toEqual([]);
      expect(result.columns).toEqual(['ID', 'LABEL']);
      expect(result.metadata).toMatchObject({
        columnCount: 2,
        columns: [{ index: 1, label: 'ID' }, { index: 2, label: 'LABEL' }],
      });
      const stream = client.executeQueryStream(`SELECT id FROM ${table} WHERE id < 0`);
      await expect(stream.next()).resolves.toEqual({ done: true, value: undefined });
      await expect(stream.next()).resolves.toEqual({ done: true, value: undefined });
    }, 60_000);

    it('streams and materializes ordered rows across result blocks', async () => {
      let count = 0;
      for await (const row of client.executeQueryStream(`SELECT id, label FROM ${table} ORDER BY id`)) {
        expect(row).toEqual({ ID: count, LABEL: `row-${count}` });
        count++;
      }
      expect(count).toBe(totalRows);
      const result = await client.executeQuery(`SELECT id, label FROM ${table} ORDER BY id`);
      expect(result.rows).toHaveLength(totalRows);
      result.rows.forEach((row, id) => expect(row).toEqual({ ID: id, LABEL: `row-${id}` }));
    }, 90_000);

    it('handles single-row and independently interleaved cursors', async () => {
      const single = client.executeQueryStream(`SELECT id FROM ${table} WHERE id = ?`, [7]);
      await expect(single.next()).resolves.toEqual({ done: false, value: { ID: 7 } });
      await expect(single.next()).resolves.toEqual({ done: true, value: undefined });
      const first = client.executeQueryStream(`SELECT id FROM ${table} WHERE id BETWEEN 10 AND 12 ORDER BY id`);
      const second = client.executeQueryStream(`SELECT id FROM ${table} WHERE id BETWEEN 20 AND 22 ORDER BY id`);
      for (let offset = 0; offset < 3; offset++) {
        await expect(first.next()).resolves.toEqual({ done: false, value: { ID: 10 + offset } });
        await expect(second.next()).resolves.toEqual({ done: false, value: { ID: 20 + offset } });
      }
      await expect(first.next()).resolves.toEqual({ done: true, value: undefined });
      await expect(second.next()).resolves.toEqual({ done: true, value: undefined });
    }, 60_000);

    it('closes a partially consumed cursor and leaves the session usable', async () => {
      let count = 0;
      for await (const row of client.executeQueryStream(`SELECT id FROM ${table} ORDER BY id`)) {
        expect(row.ID).toBe(count++);
        if (count === 10) {
          break;
        }
      }
      expect(count).toBe(10);
      await expect(client.executeQuery(`SELECT label FROM ${table} WHERE id = ?`, [totalRows - 1]))
        .resolves.toMatchObject({ rows: [{ LABEL: `row-${totalRows - 1}` }] });
    }, 60_000);
  },
);
