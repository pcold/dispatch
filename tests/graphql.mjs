// graphql.mjs <request...>
// Prints what a GraphQL server would refuse in the requests that the stubs recorded, and fails if there is anything.
// A file "linear.*" is a request body, which must also match linear.graphql. Any other file is a document, which must parse.
import { readFileSync } from 'node:fs';
import { basename } from 'node:path';
import { buildSchema, getVariableValues, parse, validate } from 'graphql';

const schema = buildSchema(readFileSync(new URL('linear.graphql', import.meta.url), 'utf8'));

function problems(file) {
  const text = readFileSync(file, 'utf8');
  try {
    if (!basename(file).startsWith('linear.')) return parse(text) && [];
    const { query, variables = {} } = JSON.parse(text);
    const document = parse(query);
    const errors = validate(schema, document);
    if (errors.length > 0) return errors;
    return getVariableValues(schema, document.definitions[0].variableDefinitions ?? [], variables).errors ?? [];
  } catch (error) {
    return [error];
  }
}

for (const file of process.argv.slice(2)) {
  for (const { message } of problems(file)) {
    console.error(`    ${message}\n      in ${readFileSync(file, 'utf8')}`);
    process.exitCode = 1;
  }
}
