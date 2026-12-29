'use strict';

const { OjpClient } = require('@openjproxy/node-driver');

async function main() {
  const endpoint = process.env.OJP_TEST_H2_ADDR || 'localhost:1059';
  const client = new OjpClient(`jdbc:ojp[${endpoint}]_h2:mem:node_release;DB_CLOSE_DELAY=-1`, {
    user: 'sa',
    password: '',
  });
  await client.connect();
  try {
    const result = await client.executeQuery('SELECT 1 AS RELEASE_VALUE');
    if (result.rows.length !== 1 || result.rows[0].RELEASE_VALUE !== 1) {
      throw new Error(`Unexpected result: ${JSON.stringify(result.rows)}`);
    }
  } finally {
    await client.close();
  }
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
