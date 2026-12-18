import { randomBytes } from 'crypto';
import { OjpClient } from '../src';
import { OjpXADataSource } from '../src/xa/OjpXADataSource';
import { OjpXAResource } from '../src/xa/OjpXAResource';
import { Xid, xidEquals } from '../src/xa/xid';
import * as XA from '../src/xa/xaConstants';
import { ojpUrl, readConnectionFixtures } from './connectionFixtures';

const enabled = process.env.OJP_ENABLE_DB2_TESTS === 'true';
const connections = readConnectionFixtures('db2_connections.csv', process.env.OJP_TEST_DB2_CSV);
const endpoint = process.env.OJP_TEST_SERVER_ENDPOINT ?? 'localhost:1059';

function newXid(): Xid {
  return { formatId: 0x4f4a50, globalTransactionId: randomBytes(16), branchQualifier: randomBytes(4) };
}

async function isRecovered(resource: OjpXAResource, xid: Xid): Promise<boolean> {
  try {
    return (await resource.recover(XA.TMSTARTRSCAN)).some((candidate) => xidEquals(candidate, xid));
  } finally {
    await resource.recover(XA.TMENDRSCAN);
  }
}

(enabled ? describe : describe.skip).each(connections)(
  'DB2 XA for %s',
  (jdbcUrl: string, user: string, fixturePassword: string) => {
    const url = ojpUrl(endpoint, jdbcUrl);
    const options = { user, password: process.env.OJP_TEST_DB2_PASSWORD ?? fixturePassword };
    const table = `ojp_node_xa_${randomBytes(6).toString('hex')}`;
    const dataSource = new OjpXADataSource(url, options);
    let setup: OjpClient;
    let created = false;

    beforeAll(async () => {
      setup = new OjpClient(url, options);
      await setup.connect();
      await setup.executeUpdate(`CREATE TABLE ${table} (id INTEGER NOT NULL PRIMARY KEY, label VARCHAR(100) NOT NULL)`);
      created = true;
    }, 60_000);

    afterAll(async () => {
      if (setup) {
        try {
          if (created) {
            await setup.executeUpdate(`DROP TABLE ${table}`);
          }
        } finally {
          await setup.close();
        }
      }
    }, 60_000);

    it('recovers a prepared branch on a separate resource and commits it on the original', async () => {
      const branch = await dataSource.getXAConnection();
      let recovery: Awaited<ReturnType<typeof dataSource.getXAConnection>> | undefined;
      const xid = newXid();
      const resource = branch.getXAResource();
      let active = false;
      let unresolved = false;
      try {
        recovery = await dataSource.getXAConnection();
        const recoveryResource = recovery.getXAResource();
        await resource.start(xid, XA.TMNOFLAGS);
        active = true;
        unresolved = true;
        await branch.getConnection().executeUpdate(
          `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [1, 'two phase'],
        );
        await resource.end(xid, XA.TMSUCCESS);
        active = false;
        expect(await resource.prepare(xid)).toBe(XA.XA_OK);
        expect(await isRecovered(recoveryResource, xid)).toBe(true);
        await resource.commit(xid, false);
        const remainsPrepared = await isRecovered(recoveryResource, xid);
        if (!remainsPrepared) {
          unresolved = false;
        }
        expect(remainsPrepared).toBe(false);
        await expect(setup.executeQuery(`SELECT label FROM ${table} WHERE id = ?`, [1]))
          .resolves.toMatchObject({ rows: [{ LABEL: 'two phase' }] });
      } finally {
        try {
          if (active) {
            await resource.end(xid, XA.TMFAIL);
          }
          if (unresolved) {
            await resource.rollback(xid);
          }
        } finally {
          try {
            await recovery?.close();
          } finally {
            await branch.close();
          }
        }
      }
    }, 90_000);

    it('rolls back a branch and commits another using one phase', async () => {
      await dataSource.withXAConnection(async (connection) => {
        const resource = connection.getXAResource();
        for (const [id, label, commit] of [
          [2, 'rolled back', false], [3, 'one phase', true],
        ] as const) {
          const xid = newXid();
          let active = false;
          let unresolved = false;
          try {
            await resource.start(xid, XA.TMNOFLAGS);
            active = true;
            unresolved = true;
            await connection.getConnection().executeUpdate(
              `INSERT INTO ${table} (id, label) VALUES (?, ?)`, [id, label],
            );
            await resource.end(xid, XA.TMSUCCESS);
            active = false;
            if (commit) {
              await resource.commit(xid, true);
            } else {
              await resource.rollback(xid);
            }
            unresolved = false;
          } finally {
            if (active) {
              await resource.end(xid, XA.TMFAIL);
            }
            if (unresolved) {
              await resource.rollback(xid);
            }
          }
        }
      });
      await expect(setup.executeQuery(`SELECT id, label FROM ${table} WHERE id IN (2, 3) ORDER BY id`))
        .resolves.toMatchObject({ rows: [{ ID: 3, LABEL: 'one phase' }] });
    }, 90_000);

    it('reports resource identity and supports resetting the transaction timeout', async () => {
      const first = await dataSource.getXAConnection();
      let second: Awaited<ReturnType<typeof dataSource.getXAConnection>> | undefined;
      try {
        second = await dataSource.getXAConnection();
        const resource = first.getXAResource();
        expect(await resource.isSameRM(second.getXAResource())).toBe(true);
        const accepted = await resource.setTransactionTimeout(120);
        const timeout = await resource.getTransactionTimeout();
        expect(timeout).toBeGreaterThanOrEqual(0);
        if (accepted) {
          expect(timeout).toBe(120);
        }
        expect(await resource.setTransactionTimeout(0)).toBe(true);
        expect(await resource.getTransactionTimeout()).toBe(0);
      } finally {
        try {
          await second?.close();
        } finally {
          await first.close();
        }
      }
    }, 60_000);
  },
);
