import { fileURLToPath } from 'node:url';
import SwaggerParser from '@apidevtools/swagger-parser';

const contractPath = process.argv[2]
  ?? fileURLToPath(new URL('../../docs/initial/develop/openapi.yaml', import.meta.url));

try {
  await SwaggerParser.bundle(contractPath, { resolve: { external: false } });
  console.log('OpenAPI document parsed and internal references resolved.');
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
