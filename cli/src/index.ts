#!/usr/bin/env node
import { realpathSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { parseArgs } from './args.js'
import { dispatchCommand } from './commands.js'
import { formatError, type CliIo } from './format.js'

export const CLI_VERSION = '0.1.0'

export async function runCli(argv: string[], partialIo?: Partial<CliIo>): Promise<number> {
  const io: CliIo = {
    stdout: partialIo?.stdout ?? ((s) => process.stdout.write(s)),
    stderr: partialIo?.stderr ?? ((s) => process.stderr.write(s)),
    isTTY: partialIo?.isTTY ?? Boolean(process.stdout.isTTY),
    env: partialIo?.env ?? process.env,
    fetchImpl: partialIo?.fetchImpl,
    version: partialIo?.version ?? CLI_VERSION,
  }
  const parsed = parseArgs(argv)
  try {
    await dispatchCommand(parsed, io)
    return 0
  } catch (err) {
    return formatError(err, io, parsed.flags)
  }
}

function isDirectExecution(): boolean {
  if (!process.argv[1]) return false
  try {
    return realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])
  } catch {
    return false
  }
}

if (isDirectExecution()) {
  runCli(process.argv.slice(2)).then((code) => {
    process.exitCode = code
  })
}
