// No environment variables, service identifiers, deployment calls or credentials.
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
function bundleQuota() {
  const text = ['watch', 'render', 'supabase', 'alerts'].map(name =>
    fs.readFileSync(path.join(__dirname, name + '.gs'), 'utf8').replace(/\r\n/g, '\n').trimEnd()
  ).join('\n\n') + '\n// End of Oneul quota monitor\n';
  new vm.Script(text, { filename: 'Code.gs' });
  return text;
}
module.exports = bundleQuota;
if (require.main === module) {
  if (process.argv.length === 2) process.stdout.write(bundleQuota());
  else if (process.argv.length === 3) fs.writeFileSync(process.argv[2], bundleQuota(), {flag:'wx'});
  else throw new Error('Usage: node bundle.cjs [new file path]');
}
