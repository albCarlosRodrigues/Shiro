import { spawn, type ChildProcess } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

import { LogFile, redact } from './log-file';
import { killTree } from './process-tree';

export interface BackendLayout {
  java: string;
  jar: string;
  staticDir: string;
  source: 'empacotado' | 'desenvolvimento';
}

export interface LayoutInput {
  packaged: boolean;
  resourcesPath: string;
  appPath: string;
  platform: NodeJS.Platform;
  env: NodeJS.ProcessEnv;
}

const exe = (platform: NodeJS.Platform) => (platform === 'win32' ? 'java.exe' : 'java');

/**
 * Onde estão o runtime Java, o serviço e a interface. No aplicativo instalado tudo vem dos recursos do
 * pacote (runtime Java incluído); no desenvolvimento, das saídas de build do monorepositório.
 */
export function resolveLayout(input: LayoutInput): BackendLayout {
  if (input.packaged) {
    return {
      java: path.join(input.resourcesPath, 'runtime', 'bin', exe(input.platform)),
      jar: path.join(input.resourcesPath, 'backend', 'squad-desktop-backend.jar'),
      staticDir: path.join(input.resourcesPath, 'frontend'),
      source: 'empacotado',
    };
  }
  const root = path.resolve(input.appPath, '..');
  const candidates = [
    input.env['SQUAD_JAVA_HOME'] && path.join(input.env['SQUAD_JAVA_HOME'], 'bin', exe(input.platform)),
    path.join(root, '.toolchain', 'runtime', 'bin', exe(input.platform)),
    input.env['JAVA_HOME'] && path.join(input.env['JAVA_HOME'], 'bin', exe(input.platform)),
  ].filter((c): c is string => !!c);
  const java = candidates.find(c => fs.existsSync(c)) ?? exe(input.platform);
  return {
    java,
    jar: path.join(root, 'backend', 'target', 'squad-desktop-backend.jar'),
    staticDir: path.join(root, 'frontend', 'dist', 'frontend', 'browser'),
    source: 'desenvolvimento',
  };
}

/** Argumentos da JVM: separados (nunca uma linha de shell), o que mantém caminhos com espaços e acentos intactos. */
export function javaArgs(layout: BackendLayout): string[] {
  return [
    '-Xms48m',
    '-Xmx768m',
    '-XX:+UseSerialGC',
    '-XX:TieredStopAtLevel=1',
    '-Dfile.encoding=UTF-8',
    '-Dstdout.encoding=UTF-8',
    '-Dstderr.encoding=UTF-8',
    '--enable-native-access=ALL-UNNAMED',
    '-jar',
    layout.jar,
  ];
}

/**
 * Fora do Windows, a JVM codifica caminhos de arquivo conforme a localidade do processo. Com localidade
 * POSIX/ASCII, uma pasta com acentos (por exemplo, "Ação") não pode nem ser aberta. Garante UTF-8.
 */
export function utf8Locale(platform: NodeJS.Platform, env: NodeJS.ProcessEnv): Record<string, string> {
  if (platform === 'win32') return {};
  const current = env['LC_ALL'] || env['LC_CTYPE'] || env['LANG'] || '';
  return /utf-?8/i.test(current) ? {} : { LC_ALL: 'C.UTF-8', LANG: 'C.UTF-8' };
}

export interface ReadyInfo {
  port: number;
  pid: number;
  version: string;
  dataDir: string;
}

export function parseReady(text: string): ReadyInfo | null {
  try {
    const value = JSON.parse(text) as Partial<ReadyInfo>;
    if (typeof value.port !== 'number' || value.port <= 0 || value.port > 65535) return null;
    return { port: value.port, pid: Number(value.pid ?? 0), version: String(value.version ?? ''), dataDir: String(value.dataDir ?? '') };
  } catch {
    return null;
  }
}

export class BackendStartError extends Error {
  constructor(message: string, readonly logTail: string) {
    super(message);
  }
}

export interface BackendOptions {
  layout: BackendLayout;
  dataDir: string;
  runDir: string;
  log: LogFile;
  parentPid: number;
  startTimeoutMs?: number;
  extraEnv?: Record<string, string>;
  onUnexpectedExit?: (code: number | null) => void;
  /** O serviço novo está esperando o anterior soltar a pasta de dados (ver DataDirLock no backend). */
  onWaitingForPreviousSession?: () => void;
}

/** Marcas que o backend escreve no log enquanto espera a pasta de dados (DataDirLock.WAITING_MARK / BUSY_MARK). */
export const DATA_LOCK_WAITING = '[pasta-de-dados-em-uso]';
export const DATA_LOCK_BUSY = '[pasta-de-dados-ocupada]';

/** Mensagem de falha na inicialização; distingue a pasta de dados ainda ocupada por outra sessão. */
export function startFailureMessage(exitCode: number | null, java: string, dataDirBusy: boolean): string {
  if (exitCode === -1) return `Não foi possível executar o Java em ${java}.`;
  if (dataDirBusy) {
    return 'Outra sessão do Shiro ainda está usando a pasta de dados. Espere alguns segundos e tente de novo.';
  }
  return `O serviço local terminou durante a inicialização (código ${exitCode}).`;
}

/** Serviço Java local: inicia em loopback com porta dinâmica e token desta inicialização, e encerra de forma ordenada. */
export class BackendProcess {
  readonly token = randomBytes(32).toString('hex');
  private child: ChildProcess | null = null;
  private ready: ReadyInfo | null = null;
  private stopping = false;

  constructor(private readonly options: BackendOptions) {}

  get origin(): string | null {
    return this.ready ? `http://127.0.0.1:${this.ready.port}` : null;
  }

  get info(): ReadyInfo | null {
    return this.ready;
  }

  async start(): Promise<ReadyInfo> {
    const { layout, dataDir, runDir, log } = this.options;
    for (const [file, label] of [[layout.jar, 'serviço (jar)'], [layout.staticDir, 'interface compilada']] as const) {
      if (!fs.existsSync(file)) throw new BackendStartError(`Arquivo do ${label} não encontrado: ${file}`, '');
    }
    fs.mkdirSync(runDir, { recursive: true });
    fs.mkdirSync(dataDir, { recursive: true });
    const readyFile = path.join(runDir, `ready-${process.pid}.json`);
    fs.rmSync(readyFile, { force: true });

    log.write(`Iniciando serviço (${layout.source}): ${layout.java} ${javaArgs(layout).join(' ')}\n`);
    const child = spawn(layout.java, javaArgs(layout), {
      cwd: dataDir,
      windowsHide: true,
      detached: process.platform !== 'win32',
      stdio: ['ignore', 'pipe', 'pipe'],
      env: {
        ...process.env,
        ...this.options.extraEnv,
        SQUAD_AUTH_TOKEN: this.token,
        SQUAD_DATA_DIR: dataDir,
        SQUAD_READY_FILE: readyFile,
        SQUAD_PARENT_PID: String(this.options.parentPid),
        SQUAD_STATIC_DIR: layout.staticDir,
        SQUAD_PORT: '0',
        // o JDK não deve herdar opções de outras ferramentas instaladas na máquina
        JAVA_TOOL_OPTIONS: '',
        _JAVA_OPTIONS: '',
        ...utf8Locale(process.platform, process.env),
      },
    });
    this.child = child;
    let waitingNotified = false;
    let dataDirBusy = false;
    const pipe = (chunk: Buffer) => {
      const text = chunk.toString('utf8');
      log.write(redact(text, this.token));
      if (!waitingNotified && text.includes(DATA_LOCK_WAITING)) {
        waitingNotified = true;
        this.options.onWaitingForPreviousSession?.();
      }
      if (text.includes(DATA_LOCK_BUSY)) dataDirBusy = true;
    };
    child.stdout?.on('data', pipe);
    child.stderr?.on('data', pipe);

    const exited = new Promise<number | null>(resolve => {
      child.once('error', err => {
        log.write(`Falha ao iniciar o Java: ${err.message}\n`);
        resolve(-1);
      });
      child.once('exit', code => resolve(code));
    });
    void exited.then(code => {
      log.write(`Serviço encerrado (código ${code}).\n`);
      const wasReady = this.ready !== null;
      this.child = null;
      if (wasReady && !this.stopping) this.options.onUnexpectedExit?.(code);
    });

    const deadline = Date.now() + (this.options.startTimeoutMs ?? 90_000);
    let exitCode: number | null | undefined;
    void exited.then(code => (exitCode = code));
    while (Date.now() < deadline) {
      if (exitCode !== undefined) {
        // o evento 'exit' pode chegar antes das últimas linhas do stdout: dá um instante para a marca da trava aparecer
        if (exitCode !== -1) await delay(200);
        throw new BackendStartError(startFailureMessage(exitCode, layout.java, dataDirBusy), log.tail());
      }
      const ready = fs.existsSync(readyFile) ? parseReady(fs.readFileSync(readyFile, 'utf8')) : null;
      if (ready) {
        this.ready = ready;
        fs.rmSync(readyFile, { force: true });
        await this.request('GET', '/api/health');
        log.write(`Serviço pronto na porta ${ready.port}.\n`);
        return ready;
      }
      await delay(100);
    }
    log.write('WARN inicializacao acionando killTree por tempo esgotado.\n');
    await killTree(child);
    throw new BackendStartError('O serviço local não ficou pronto a tempo.', log.tail());
  }

  /** Chamada autenticada à API local (o token vai no cabeçalho, nunca na URL). */
  async request<T = unknown>(method: 'GET' | 'POST', pathname: string, timeoutMs = 8_000): Promise<T> {
    if (!this.origin) throw new Error('serviço não iniciado');
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    try {
      const response = await fetch(this.origin + pathname, {
        method,
        headers: { Authorization: `Bearer ${this.token}`, 'X-Squad-Client': 'squad-desktop-shell' },
        signal: controller.signal,
      });
      const text = await response.text();
      if (!response.ok) throw new Error(`HTTP ${response.status} em ${pathname}`);
      return (text ? JSON.parse(text) : null) as T;
    } finally {
      clearTimeout(timer);
    }
  }

  async activeWork(timing: ShutdownLog): Promise<{ active: boolean; runs: number } | null> {
    const check = performance.now();
    try {
      const work = await this.request<{ active: boolean; runs: number }>('GET', '/api/system/active-work', 3_000);
      timing.phase('activeWork', check, 'ok');
      return work;
    } catch {
      timing.phase('activeWork', check, 'falha');
      return null;
    }
  }

  /** Encerramento ordenado: o serviço cancela execuções e encerra os processos do Claude Code; depois força, se preciso. */
  async stop(graceMs = 12_000, timing = new ShutdownLog(this.options.log)): Promise<void> {
    const child = this.child;
    if (!child) {
      timing.total('sem_processo');
      return;
    }
    this.stopping = true;
    const exited = new Promise<void>(resolve => {
      if (child.exitCode !== null) resolve();
      else child.once('exit', () => resolve());
    });
    let forced = false;
    try {
      const post = performance.now();
      const ok = await this.request('POST', '/api/system/shutdown', 3_000).then(() => true, () => false);
      timing.phase('postShutdown', post, ok ? 'ok' : 'falha');

      const wait = performance.now();
      const finished = await Promise.race([exited.then(() => true), delay(graceMs).then(() => false)]);
      timing.phase('waitExit', wait, finished ? 'ok' : 'timeout');
      if (!finished) {
        forced = true;
        this.options.log.write('WARN shutdown origem=shell acionando killTree por tempo esgotado.\n');
        const kill = performance.now();
        await killTree(child);
        timing.phase('killTree', kill, 'ok');
      }
    } finally {
      timing.total(forced ? 'forcado' : 'normal', child.exitCode);
    }
  }
}

/** Um relógio por tentativa de saída, desde a consulta de trabalho ativo até a saída da JVM. */
export class ShutdownLog {
  private readonly started = performance.now();

  constructor(private readonly log: LogFile) {}

  phase(name: 'activeWork' | 'confirmacao' | 'postShutdown' | 'waitExit' | 'killTree', since: number,
        result: 'ok' | 'falha' | 'timeout'): void {
    const now = performance.now();
    this.log.write(`shutdown fase=${name} ms=${Math.floor(now - since)} total_ms=${Math.floor(now - this.started)} origem=shell resultado=${result}\n`);
  }

  total(result: 'normal' | 'forcado' | 'cancelado' | 'sem_processo', code: number | null = null): void {
    const ms = Math.floor(performance.now() - this.started);
    this.log.write(`shutdown fase=total ms=${ms} total_ms=${ms} origem=shell resultado=${result} codigo=${code ?? 'desconhecido'}\n`);
  }
}

function delay(ms: number): Promise<void> {
  return new Promise(resolve => setTimeout(resolve, ms));
}
