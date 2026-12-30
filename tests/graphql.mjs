// graphql.mjs <directory>
// Prints what a GraphQL server would refuse in the requests that the stubs recorded, and fails if there is anything.
// <directory> has a directory for each test. There, "linear.*" is a request body, which must also match linear.graphql,
// and "github.*" is a document, which must parse.
import { readdirSync, readFileSync } from 'node:fs';
import { buildSchema, getVariableValues, parse, validate } from 'graphql';

const schema = buildSchema(readFileSync(new URL('linear.graphql', import.meta.url), 'utf8'));

function problems(name, text) {
  try {
    if (name.startsWith('github.')) return parse(text) && [];
    const { query, variables = {} } = JSON.parse(text);
    const document = parse(query);
    const errors = validate(schema, document);
    if (errors.length > 0) return errors;
    return getVariableValues(schema, document.definitions[0].variableDefinitions ?? [], variables).errors ?? [];
  } catch (error) {
    return [error];
  }
}

const [directory] = process.argv.slice(2);
for (const test of readdirSync(directory)) {
  // A name with a dot in front is a request that its stub did not finish writing.
  for (const name of readdirSync(`${directory}/${test}`).filter((file) => !file.startsWith('.'))) {
    const text = readFileSync(`${directory}/${test}/${name}`, 'utf8');
    for (const { message } of problems(name, text)) {
      console.log(`FAIL GraphQL request of ${test}: ${message}\n${text}`);
      process.exitCode = 1;
    }
  }
}
