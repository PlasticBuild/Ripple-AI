// Executes a pure Rust WASI test harness. No preopened filesystem directories.
import { WASI } from 'node:wasi';
import { readFile } from 'node:fs/promises';

const [wasm, ...args] = process.argv.slice(2);
if (!wasm) throw new Error('Expected a wasm32-wasip1 test executable');
const wasi = new WASI({ version: 'preview1', args: [wasm, ...args], env: {}, preopens: {}, returnOnExit: true });
const module = await WebAssembly.compile(await readFile(wasm));
const instance = await WebAssembly.instantiate(module, wasi.getImportObject());
process.exitCode = wasi.start(instance);

