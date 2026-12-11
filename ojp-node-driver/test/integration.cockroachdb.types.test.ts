import { randomBytes } from 'crypto';
import { OjpClient, OjpTypedParam, ParameterType } from '../src';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_COCKROACHDB_TESTS === 'true';
const connections = readConnectionFixtures('cockroachdb_connections.csv', process.env.OJP_TEST_COCKROACHDB_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';

(enabled ? describe : describe.skip).each(connections)(
  'CockroachDB boundary types for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const table = `ojp_node_cr_types_${randomBytes(6).toString('hex')}`;
    const client = new OjpClient(ojpUrl(endpoint, jdbcUrl), {
      user,
      password: process.env.OJP_TEST_PASSWORD ?? fixturePassword,
    });

    beforeAll(async () => {
      await client.connect();
      await client.executeUpdate(
        `CREATE TABLE ${table} (id INT4 PRIMARY KEY, number_value INT8, text_value STRING, `
        + 'binary_value BYTES, decimal_value DECIMAL(30,4), uuid_value UUID)',
      );
    }, 60_000);

    afterEach(async () => {
      await client.executeUpdate(`DELETE FROM ${table}`);
    }, 30_000);

    afterAll(async () => {
      try {
        await client.executeUpdate(`DROP TABLE IF EXISTS ${table}`);
      } finally {
        await client.close();
      }
    }, 60_000);

    it.each([
      [-9223372036854775808n],
      [-9007199254740993n],
      [0n],
      [9007199254740993n],
      [9223372036854775807n],
    ])('round-trips signed INT8 boundary %s without precision loss', async (value) => {
      expect(await client.executeUpdate(`INSERT INTO ${table} (id, number_value) VALUES (?, ?)`, [1, value])).toBe(1);
      const result = await client.executeQuery(`SELECT number_value FROM ${table} WHERE id = ?`, [1]);
      expect(result.columns).toEqual(['number_value']);
      expect(result.rows).toEqual([{ number_value: value }]);
    }, 30_000);

    it.each([
      [''],
      ['quotes: \' " and ?'],
      ['multilingual: π 中文 🚀'],
      ['long Unicode 🚀'.repeat(5_000)],
    ])('round-trips text boundary %# through a prepared statement', async (value) => {
      const statement = client.prepareStatement(`INSERT INTO ${table} (id, text_value) VALUES (?, ?)`);
      try {
        expect(await statement.executeUpdate([1, value])).toBe(1);
      } finally {
        await statement.close();
      }
      expect((await client.executeQuery(`SELECT text_value FROM ${table} WHERE id = ?`, [1])).rows)
        .toEqual([{ text_value: value }]);
    }, 30_000);

    it.each([
      [Buffer.alloc(0)],
      [Buffer.from([0])],
      [Buffer.from([0, 0x7f, 0x80, 0xff, 0])],
      [Buffer.alloc(131_079, 0xa5)],
    ])('round-trips binary boundary %# byte-for-byte', async (value) => {
      expect(await client.executeUpdate(`INSERT INTO ${table} (id, binary_value) VALUES (?, ?)`, [1, value])).toBe(1);
      const rows = (await client.executeQuery(`SELECT binary_value FROM ${table} WHERE id = ?`, [1])).rows;
      expect(rows).toEqual([{ binary_value: value }]);
      expect(Buffer.isBuffer(rows[0].binary_value)).toBe(true);
    }, 60_000);

    it.each([
      ['0.0000'],
      ['-1.0001'],
      ['99999999999999999999.9999'],
      ['-99999999999999999999.9999'],
    ])('preserves exact DECIMAL %s', async (value) => {
      const decimal = new OjpTypedParam(value, ParameterType.BIG_DECIMAL);
      expect(await client.executeUpdate(`INSERT INTO ${table} (id, decimal_value) VALUES (?, ?)`, [1, decimal])).toBe(1);
      expect((await client.executeQuery(`SELECT decimal_value FROM ${table} WHERE id = ?`, [1])).rows)
        .toEqual([{ decimal_value: value }]);
    }, 30_000);

    it('binds a UUID and retrieves its canonical text alongside NULL values', async () => {
      const uuid = '550e8400-e29b-41d4-a716-446655440000';
      expect(await client.executeUpdate(
        `INSERT INTO ${table} (id, uuid_value) VALUES (?, CAST(? AS UUID))`, [1, uuid],
      )).toBe(1);
      const result = await client.executeQuery(
        `SELECT CAST(uuid_value AS STRING) AS uuid_value, number_value, binary_value FROM ${table} WHERE id = ?`, [1],
      );
      expect(result.columns).toEqual(['uuid_value', 'number_value', 'binary_value']);
      expect(result.rows).toEqual([{ uuid_value: uuid, number_value: null, binary_value: null }]);
    }, 30_000);
  },
);
