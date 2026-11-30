import { randomBytes } from 'crypto';
import { OjpClient } from '../src';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_TESTS === 'true';
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';

(enabled ? describe : describe.skip).each(connections)(
  'DB2 LOBs for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const url = ojpUrl(endpoint, jdbcUrl);
    const options = { user, password: process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword };
    const table = `ojp_node_lob_${randomBytes(6).toString('hex')}`;
    let client: OjpClient;
    let created = false;

    beforeAll(async () => {
      client = new OjpClient(url, options);
      await client.connect();
      await client.executeUpdate(
        `CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY, binary_value BLOB(2M), text_value CLOB(2M))`,
      );
      created = true;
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

    it('uploads and hydrates multi-chunk BLOB and Unicode CLOB values', async () => {
      const binary = Buffer.alloc(131_113);
      for (let index = 0; index < binary.length; index++) {
        binary[index] = (index * 31) % 256;
      }
      const text = `${'x'.repeat(65_535)}🚀 DB2 Unicode 中文`;
      const encoded = Buffer.from(text, 'utf8');
      const blob = await client.createLob((async function* chunks() {
        for (let offset = 0; offset < binary.length; offset += 16_383) {
          yield binary.subarray(offset, Math.min(offset + 16_383, binary.length));
        }
      }()), 'BLOB');
      const clob = await client.createLob((async function* chunks() {
        yield encoded.subarray(0, 65_536);
        yield encoded.subarray(65_536);
      }()), 'CLOB');
      expect(await client.executeUpdate(
        `INSERT INTO ${table} (id, binary_value, text_value) VALUES (?, ?, ?)`, [1, blob, clob],
      )).toBe(1);
      const result = await client.executeQuery(
        `SELECT binary_value, text_value FROM ${table} WHERE id = ?`, [1],
      );
      expect(result.rows).toEqual([{ BINARY_VALUE: binary, TEXT_VALUE: text }]);
      const streamed = await new Promise<Buffer>((resolve, reject) => {
        const chunks: Buffer[] = [];
        client.readLobStream(blob).on('data', (chunk: Buffer) => chunks.push(chunk))
          .on('end', () => resolve(Buffer.concat(chunks))).on('error', reject);
      });
      expect(streamed).toEqual(binary);
    }, 90_000);

    it('distinguishes empty BLOB and CLOB values from NULL', async () => {
      const blob = await client.createLob(Buffer.alloc(0), 'BLOB');
      const clob = await client.createLob('', 'CLOB');
      await client.executeUpdate(
        `INSERT INTO ${table} (id, binary_value, text_value) VALUES (?, ?, ?)`, [2, blob, clob],
      );
      const insert = client.prepareStatement(
        `INSERT INTO ${table} (id, binary_value, text_value) VALUES (?, ?, ?)`,
      );
      try {
        insert.setParameter(1, 3);
        insert.setNull(2, 2004);
        insert.setNull(3, 2005);
        await insert.executeUpdate();
      } finally {
        await insert.close();
      }
      const result = await client.executeQuery(
        `SELECT id, binary_value, text_value FROM ${table} WHERE id IN (2, 3) ORDER BY id`,
      );
      expect(result.rows).toEqual([
        { ID: 2, BINARY_VALUE: Buffer.alloc(0), TEXT_VALUE: '' },
        { ID: 3, BINARY_VALUE: null, TEXT_VALUE: null },
      ]);
    }, 60_000);
  },
);
