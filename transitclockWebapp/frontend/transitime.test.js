import { describe, it, expect } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';

function loadEscapeHtml() {
  const srcPath = path.resolve(import.meta.dirname, '../src/main/webapp/javascript/transitime.js');
  const code = fs.readFileSync(srcPath, 'utf8');
  const context = {};
  vm.runInNewContext(code, context);
  return context.escapeHtml;
}

describe('escapeHtml in transitime.js', () => {
  const escapeHtml = loadEscapeHtml();

  it('escapes HTML metacharacters and handles nullish values', () => {
    expect(escapeHtml(null)).toBe('');
    expect(escapeHtml(undefined)).toBe('');
    expect(escapeHtml(0)).toBe('0');
    expect(escapeHtml(`<img src=x onerror="alert('1')">&`)).toBe(
      '&lt;img src=x onerror=&quot;alert(&#39;1&#39;)&quot;&gt;&amp;'
    );
  });
});
