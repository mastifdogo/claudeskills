// Copied into a Node app as lib/backup-folder.mjs (the devotion server's
// server/src/backup-folder.js). See references/backups.md.
//
// The backup folder: a folder on the NAS that the Proxmox host mounts and
// passes into the container at /backup (BACKUP_DIR). While it is mounted,
// backups go there as ordinary files and the NFS export settings are not
// used: the container needs no NFS of its own.
//
// folderClient() answers the same calls as the NFS client (assets/nfs-client.ts:
// mkdirp, walk, readdir, lookup, upload, download, remove, removeTree, rename,
// freeBytes), with a folder's path where NFS has a file handle, so code
// written for withNfs() writes either one the same way.
//
// /backup must be a mount point: an empty /backup on the container's own disk
// would be lost with the container, so it is never used
// (BACKUP_DIR_MOUNT_CHECK=0 skips that check, for tests).

import { copyFile, mkdir, readdir, rename, rm, stat, statfs, unlink } from 'node:fs/promises';
import { statSync } from 'node:fs';
import path from 'node:path';
const NF4REG = 1; // the NFS client's file types, so callers can't tell the difference
const NF4DIR = 2;

/** The backup folder, or null when there is none (missing, or not a mount point). */
export function backupFolder(env = process.env) {
	const dir = path.resolve(env.BACKUP_DIR || '/backup');
	try {
		const st = statSync(dir);
		if (!st.isDirectory()) return null;
		if (env.BACKUP_DIR_MOUNT_CHECK === '0') return dir;
		return statSync(path.dirname(dir)).dev !== st.dev ? dir : null;
	} catch (err) {
		// There but not to be opened (the host's mount stopped, the NAS refuses):
		// still the backup folder, so the backup fails and says why rather than
		// quietly going to the NFS export instead.
		return ['ENOENT', 'ENOTDIR'].includes(err.code) ? null : dir;
	}
}

// One name inside the folder: no path separators, never "." or "..".
const usable = (name) => typeof name === 'string' && name.length > 0 && name.length <= 255 && !/[/\\\0]/.test(name) && name !== '.' && name !== '..';

function inside(root, rel) {
	const parts = String(rel || '').split('/').filter(Boolean);
	for (const p of parts) if (!usable(p)) throw new Error(`${p} is not a usable folder name`);
	return path.join(root, ...parts);
}

function child(dir, name) {
	if (!usable(name)) throw new Error(`${name} is not a usable file name`);
	return path.join(dir, name);
}

const entry = (name, full, st) => ({ name, fh: full, attr: { type: st.isDirectory() ? NF4DIR : st.isFile() ? NF4REG : 0, size: st.size, mtime: st.mtimeMs } });

/** What a failed write means on the host, for a person (the app runs as uid). */
export function folderHint(err, uid = process.getuid?.() ?? 990) {
	if (['EACCES', 'EPERM', 'EROFS'].includes(err.code)) {
		return ` On the Proxmox host, pass the folder in again: sh pve-template.sh backup <ctid> <the folder on the NAS>. In the container it then belongs to the app's user (uid ${uid}), and the NAS sees only the Proxmox host. Also check the mount point isn't read-only (pct config <ctid>).`;
	}
	if (err.code === 'ENOTCONN') return ` The Proxmox host's mount of the folder stopped. On the Proxmox host: systemctl restart nas-share-<ctid>-backup, then pct reboot <ctid>.`;
	if (err.code === 'ENOSPC') return ' The NAS is full.';
	if (['EIO', 'ESTALE', 'ETIMEDOUT'].includes(err.code)) return ' The NAS may be off or unreachable from the Proxmox host.';
	return '';
}

/** The NFS client's calls, on the backup folder. */
export function folderClient(root) {
	return {
		root,
		async mkdirp(rel) {
			const d = inside(root, rel);
			await mkdir(d, { recursive: true, mode: 0o750 });
			return d;
		},
		async walk(rel) {
			const d = inside(root, rel);
			const st = await stat(d).catch(() => null);
			return st?.isDirectory() ? d : null;
		},
		async readdir(dir) {
			const out = [];
			for (const name of await readdir(dir)) {
				const full = path.join(dir, name);
				const st = await stat(full).catch(() => null);
				if (st) out.push(entry(name, full, st));
			}
			return out;
		},
		async lookup(dir, name) {
			const full = child(dir, name);
			const st = await stat(full).catch((e) => (e.code === 'ENOENT' ? null : Promise.reject(e)));
			return st ? entry(name, full, st) : null;
		},
		async upload(dir, name, src) {
			await copyFile(src, child(dir, name));
		},
		async download(fh, dest) {
			await copyFile(fh, dest);
		},
		async remove(dir, name) {
			await unlink(child(dir, name));
		},
		async removeTree(dir, name) {
			await rm(child(dir, name), { recursive: true, force: true });
		},
		async rename(fromDir, from, toDir, to) {
			await rename(child(fromDir, from), child(toDir, to));
		},
		async freeBytes(fh = root) {
			const s = await statfs(fh);
			return s.bavail * s.bsize;
		},
	};
}
