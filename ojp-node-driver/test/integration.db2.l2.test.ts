import { randomBytes } from 'crypto';
import { OjpClient, OjpTypedParam, ParameterType } from '../src';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_TESTS === 'true';
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';

(enabled ? describe : describe.skip).each(connections)(
  'DB2 typed statements for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const url = ojpUrl(endpoint, jdbcUrl);
    const options = { user, password: process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword };
    const table = `ojp_node_types_${randomBytes(6).toString('hex')}`;
    let client: OjpClient;
    let created = false;

    beforeAll(async () => {
      client = new OjpClient(url, options);
      await client.connect();
      await client.executeUpdate(
        `CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(100), big_value BIGINT, `
        + 'amount DECIMAL(18,4), flag BOOLEAN, event_date DATE, event_time TIME, '
        + 'event_timestamp TIMESTAMP, payload VARBINARY(100))',
      );
      created = true;
    }, 60_000);

    afterEach(async () => {
      if (created) {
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

    it('round-trips typed parameters, binary, temporal values and typed NULLs', async () => {
      const date = new Date('2025-03-29T00:00:00.000Z');
      const time = new Date('1970-01-01T11:12:13.000Z');
      const timestamp = new Date('2025-03-30T21:22:23.456Z');
      const payload = Buffer.from([0, 0x41, 0x80, 0xff]);
      const insert = client.prepareStatement(
        `INSERT INTO ${table} (id, label, big_value, amount, flag, event_date, event_time, event_timestamp, payload) `
        + 'VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)',
      );
      try {
        insert.setParameter(1, 1);
        insert.setParameter(2, 'DB2 text 中文');
        insert.setParameter(3, 33333333333333n);
        insert.setParameter(4, new OjpTypedParam('50000.5000', ParameterType.BIG_DECIMAL));
        insert.setParameter(5, true);
        insert.setParameter(6, new OjpTypedParam(date, ParameterType.DATE));
        insert.setParameter(7, new OjpTypedParam(time, ParameterType.TIME));
        insert.setParameter(8, new OjpTypedParam(timestamp, ParameterType.TIMESTAMP));
        insert.setParameter(9, payload);
        expect(await insert.executeUpdate()).toBe(1);
        insert.clearParameters();
        insert.setParameter(1, 2);
        [12, -5, 3, 16, 91, 92, 93, -3].forEach((sqlType, index) => insert.setNull(index + 2, sqlType));
        expect(await insert.executeUpdate()).toBe(1);
      } finally {
        await insert.close();
      }
      const result = await client.executeQuery(`SELECT * FROM ${table} ORDER BY id`);
      expect(result.columns).toEqual([
        'ID', 'LABEL', 'BIG_VALUE', 'AMOUNT', 'FLAG', 'EVENT_DATE', 'EVENT_TIME', 'EVENT_TIMESTAMP', 'PAYLOAD',
      ]);
      expect(result.rows).toHaveLength(2);
      expect(result.rows[0]).toMatchObject({
        ID: 1, LABEL: 'DB2 text 中文', BIG_VALUE: 33333333333333n, AMOUNT: '50000.5000', FLAG: true, PAYLOAD: payload,
      });
      expect((result.rows[0].EVENT_DATE as Date).toISOString()).toBe(date.toISOString());
      expect(result.rows[0].EVENT_TIME).toEqual({ hours: 11, minutes: 12, seconds: 13 });
      expect((result.rows[0].EVENT_TIMESTAMP as Date).toISOString()).toBe(timestamp.toISOString());
      expect(result.rows[1]).toEqual({
        ID: 2, LABEL: null, BIG_VALUE: null, AMOUNT: null, FLAG: null, EVENT_DATE: null,
        EVENT_TIME: null, EVENT_TIMESTAMP: null, PAYLOAD: null,
      });
    }, 60_000);

    it('supports repeated prepared bindings and plain and prepared batches', async () => {
      const statement = client.createStatement();
      try {
        await statement.addBatch(`INSERT INTO ${table} (id, label) VALUES (1, 'plain one')`);
        await statement.addBatch(`INSERT INTO ${table} (id, label) VALUES (2, 'plain two')`);
        expect(await statement.executeBatch()).toEqual([1, 1]);
      } finally {
        await statement.close();
      }
      const insert = client.prepareStatement(`INSERT INTO ${table} (id, label) VALUES (?, ?)`);
      try {
        insert.setParameter(1, 3);
        insert.setParameter(2, 'first');
        expect(await insert.executeUpdate()).toBe(1);
        insert.setParameter(1, 4);
        insert.setParameter(2, 'second');
        expect(await insert.executeUpdate()).toBe(1);
        await insert.addBatch([5, 'batch one']);
        await insert.addBatch([6, 'batch two']);
        expect(await insert.executeBatch()).toEqual([1, 1]);
      } finally {
        await insert.close();
      }
      await expect(client.executeQuery(`SELECT id, label FROM ${table} ORDER BY id`)).resolves.toMatchObject({
        rows: [
          { ID: 1, LABEL: 'plain one' }, { ID: 2, LABEL: 'plain two' },
          { ID: 3, LABEL: 'first' }, { ID: 4, LABEL: 'second' },
          { ID: 5, LABEL: 'batch one' }, { ID: 6, LABEL: 'batch two' },
        ],
      });
    }, 60_000);

    it('returns generated identity keys from plain and prepared statements', async () => {
      const keyTable = `${table}_keys`;
      await client.executeUpdate(
        `CREATE TABLE ${keyTable} (id INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, label VARCHAR(100))`,
      );
      try {
        const generated: unknown[] = [];
        const plain = client.createStatement();
        try {
          expect(await plain.executeUpdate(
            `INSERT INTO ${keyTable} (label) VALUES (?)`, ['plain'], { generatedKeys: ['ID'] },
          )).toBe(1);
          const keys = await plain.getGeneratedKeys();
          expect(keys.rows).toHaveLength(1);
          expect(keys.rows[0].ID).toBeDefined();
          generated.push(keys.rows[0].ID);
        } finally {
          await plain.close();
        }
        const prepared = client.prepareStatement(
          `INSERT INTO ${keyTable} (label) VALUES (?)`, { generatedKeys: ['ID'] },
        );
        try {
          expect(await prepared.executeUpdate(['prepared'])).toBe(1);
          const keys = await prepared.getGeneratedKeys();
          expect(keys.rows).toHaveLength(1);
          expect(keys.rows[0].ID).toBeDefined();
          generated.push(keys.rows[0].ID);
        } finally {
          await prepared.close();
        }
        const rows = (await client.executeQuery(`SELECT id, label FROM ${keyTable} ORDER BY id`)).rows;
        expect(rows.map((row) => row.LABEL)).toEqual(['plain', 'prepared']);
        expect(rows[0].ID).not.toEqual(rows[1].ID);
        expect(generated).toEqual(rows.map((row) => row.ID));
      } finally {
        await client.executeUpdate(`DROP TABLE ${keyTable}`);
      }
    }, 60_000);

    it('returns rows from direct and prepared DB2 data-change table statements', async () => {
      const sql = `SELECT id, label FROM FINAL TABLE (INSERT INTO ${table} (id, label) VALUES (?, ?))`;
      const statement = client.createStatement();
      try {
        await expect(statement.execute(sql, [11, 'direct'])).resolves.toMatchObject({
          kind: 'query', result: { rows: [{ ID: 11, LABEL: 'direct' }] },
        });
      } finally {
        await statement.close();
      }
      const prepared = client.prepareStatement(sql);
      try {
        await expect(prepared.executeQuery([12, 'prepared']))
          .resolves.toMatchObject({ rows: [{ ID: 12, LABEL: 'prepared' }] });
      } finally {
        await prepared.close();
      }
      await expect(client.executeQuery(`SELECT id, label FROM ${table} ORDER BY id`)).resolves.toMatchObject({
        rows: [{ ID: 11, LABEL: 'direct' }, { ID: 12, LABEL: 'prepared' }],
      });
    }, 60_000);
  },
);
