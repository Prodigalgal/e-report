import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import path from 'node:path';
import test from 'node:test';

const require = createRequire(import.meta.url);
const expoRequire = createRequire(require.resolve('expo/package.json'));
const cliManifest = expoRequire.resolve('@expo/cli/package.json');
const cliRoot = path.dirname(cliManifest);
const { validate } = createRequire(cliManifest)('@expo/schema-utils');
const { PluginSchema, DevToolsPluginOutputSchema } = require(
  path.join(cliRoot, 'build/src/start/server/devtools/DevToolsPlugin.schema.js')
);

const plugin = {
  packageName: 'acceptance-plugin', packageRoot: '/acceptance',
  cliExtensions: {
    description: 'Schema compatibility verification', entryPoint: 'index.js',
    commands: [{ name: 'inspect', title: 'Inspect', environments: ['cli', 'mcp'], parameters: [
      { name: 'limit', type: 'number' }, { name: 'verbose', type: 'confirm' }, { name: 'query', type: 'text' },
    ] }],
  },
};

test('Expo CLI 插件 schema 校验命令环境和参数类型', () => {
  assert.doesNotThrow(() => validate(PluginSchema, plugin));
  assert.throws(() => validate(PluginSchema, { ...plugin, packageName: '' }));
  const invalidPlugin = structuredClone(plugin);
  invalidPlugin.cliExtensions.commands[0].parameters[0].type = 'unsupported';
  assert.throws(() => validate(PluginSchema, invalidPlugin));
});

test('Expo CLI 输出 schema 接受有效文本并拒绝未知类型', () => {
  assert.doesNotThrow(() => validate(DevToolsPluginOutputSchema, [{ type: 'text', text: 'ready', level: 'info' }]));
  assert.throws(() => validate(DevToolsPluginOutputSchema, [{ type: 'unknown' }]));
  assert.throws(() => validate(DevToolsPluginOutputSchema, [{ type: 'text', text: 1, level: 'info' }]));
});
