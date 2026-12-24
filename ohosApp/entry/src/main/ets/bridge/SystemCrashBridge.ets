import { util } from '@kit.ArkTS';
import fs from '@ohos.file.fs';
import { hiAppEvent } from '@kit.PerformanceAnalysisKit';
import legado from 'liblegado_napi.so';

const FAULT_LOG_MAX_BYTES: number = 1024 * 1024;

interface FaultLog {
  path: string;
  stat: fs.Stat;
  content: string;
  complete: boolean;
}

function readFaultLog(path: string): FaultLog | null {
  try {
    const file = fs.openSync(path, fs.OpenMode.READ_ONLY);
    try {
      const stat = fs.statSync(file.fd);
      if (!stat.isFile() || stat.size <= 0) return null;
      const buffer = new ArrayBuffer(Math.min(stat.size, FAULT_LOG_MAX_BYTES));
      const length = fs.readSync(file.fd, buffer);
      const decoder = util.TextDecoder.create('utf-8');
      const content = decoder.decodeToString(new Uint8Array(buffer, 0, length));
      // 截断、短读、编码损失和 C 字符串不能传递的 NUL 都不能视为完整归档。
      const complete = length === stat.size && content.length > 0 &&
        !content.includes('\uFFFD') && !content.includes('\u0000');
      return { path: path, stat: stat, content: content.replace(/\u0000/g, '\\0'), complete: complete };
    } finally {
      fs.closeSync(file);
    }
  } catch (e) {
    console.error('[Legado] readFaultLog failed: ' + JSON.stringify(e));
    return null;
  }
}

function deleteArchivedLog(log: FaultLog): void {
  try {
    // 保存期间若系统替换或追加了文件，保留新现场。
    const current = fs.statSync(log.path);
    if (current.ino === log.stat.ino && current.size === log.stat.size &&
      current.mtime === log.stat.mtime && current.ctime === log.stat.ctime) {
      fs.unlinkSync(log.path);
    }
  } catch (e) {
    console.error('[Legado] deleteFaultLog failed: ' + JSON.stringify(e));
  }
}

export function reportSystemCrash(info: hiAppEvent.AppEventInfo): void {
  try {
    const params = info.params as Record<string, Object>;
    const lines: string[] = ['system_crash_params=' + JSON.stringify(params)];
    const archived: FaultLog[] = [];
    const paths = params['external_log'];
    if (Array.isArray(paths)) {
      for (const path of paths as string[]) {
        if (typeof path !== 'string' || path.length === 0) continue;
        lines.push('fault_log_path=' + path);
        const log = readFaultLog(path);
        if (log === null) continue;
        lines.push(log.complete ? 'fault_log_content:' : 'fault_log_partial:');
        lines.push(log.content);
        if (log.complete) archived.push(log);
      }
    }
    if (legado.reportHostException('ohos-system-crash', lines.join('\n')) !== true) {
      console.error('[Legado] crash archive unconfirmed, retaining system logs');
      return;
    }
    for (const log of archived) deleteArchivedLog(log);
  } catch (e) {
    console.error('[Legado] reportSystemCrash failed: ' + JSON.stringify(e));
  }
}
