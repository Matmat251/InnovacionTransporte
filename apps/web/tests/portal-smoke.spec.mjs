import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';

const webRoot = path.resolve(import.meta.dirname, '..');

function readAllFiles(dir, ext) {
  let out = '';
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      out += '\n' + readAllFiles(full, ext);
    } else if (entry.name.endsWith(ext)) {
      out += '\n' + fs.readFileSync(full, 'utf8');
    }
  }
  return out;
}

test('portal aplica diseño Stitch AndesRoute Central con etiquetas y 4 bloques operativos', () => {
  const srcApp = path.join(webRoot, 'src/app');
  const html = readAllFiles(srcApp, '.html');
  const ts = readAllFiles(srcApp, '.ts');
  assert.match(html, /AndesRoute/);
  assert.match(html, /PE-22/);
  assert.doesNotMatch(html, /\bDemo\b|Simulador|Simular|Simulación|SIMULADA|Demo2026!/);
  assert.match(html, /Información insuficiente/);
  assert.match(html, /Por verificar/);
  assert.match(ts, /America\/Lima/);
  assert.match(html, /1\. Pronóstico por tramo/);
  assert.match(html, /2\. Alertas viales/);
  assert.match(html, /Sincronizar SENAMHI WFS/);
  assert.match(html, /3\. Riesgo experimental/);
  assert.match(html, /Copiloto Groq IA/);
  assert.match(html, /Imprimir comprobante/);
  assert.match(html, /Métricas MLOps/);
  assert.match(html, /Observabilidad y Resiliencia/);
  assert.match(html, /Exportar Dataset ML/);
  assert.match(html, /Bitácora de Auditoría/);
  assert.match(html, /Exportar CSV/);
  assert.match(html, /4\. Control de contingencias/);
  assert.match(html, /Distribución de Cabina/);
  assert.match(html, /ANDESROUTE CARGO/);
  assert.match(html, /RECIBIDA/);
  assert.match(html, /EN_TRANSPORTE/);
  assert.match(html, /ENTREGADA/);
  assert.match(html, /CANCELADA/);
  assert.match(html, /Análisis Contrafactual de Despacho/);
  assert.match(html, /Física de Descenso/);
  assert.match(html, /Idempotency-Key/);
});

test('proxy y nginx reenvían /api/v1 y aplican cabeceras de seguridad OWASP', () => {
  const proxyConf = JSON.parse(fs.readFileSync(path.join(webRoot, 'proxy.conf.json'), 'utf8'));
  assert.ok(proxyConf['/api/v1']);
  const nginxConf = fs.readFileSync(path.join(webRoot, 'nginx.conf'), 'utf8');
  assert.match(nginxConf, /location \/api\/v1\//);
  assert.match(nginxConf, /location = \/healthz/);
  assert.match(nginxConf, /X-Content-Type-Options/);
  assert.match(nginxConf, /X-Frame-Options/);
  assert.match(nginxConf, /Content-Security-Policy/);
});

test('compilación Angular genera dist/web/browser/index.html con tokens Tailwind de Stitch', () => {
  const indexPath = path.join(webRoot, 'dist/web/browser/index.html');
  assert.equal(fs.existsSync(indexPath), true, 'Ejecuta npm run build antes de npm test');
  const html = fs.readFileSync(indexPath, 'utf8');
  assert.match(html, /lang="es"/);
  assert.match(html, /AndesRoute Central/);
  assert.match(html, /tailwind\.config/);
});
