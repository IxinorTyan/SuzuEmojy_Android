"""Losslessly recompress an unsigned APK; align and sign the output afterwards.

Only DEFLATE streams change. Every entry is retained with identical decoded bytes,
compression method and ZIP attributes. Stored Android resources remain stored.
The original APK is never modified. APK signing blocks are intentionally omitted.
"""
import argparse
import copy
from concurrent.futures import ProcessPoolExecutor, as_completed
import hashlib
from pathlib import Path
import struct
import sys
import zipfile
import zlib


def recompress(job):
    name, data, original, iterations, cache = job
    import zopfli.zlib
    key = hashlib.sha256(data).hexdigest() + f"-zopfli-{iterations}.deflate"
    cached = cache / key if cache else None
    if cached and cached.exists():
        encoded = cached.read_bytes()
    else:
        encoded = zopfli.zlib.compress(data, numiterations=iterations)[2:-4]
        if cached:
            cached.write_bytes(encoded)
    # More iterations do not always win. Reuse the smallest previously tested
    # stream for the same decoded bytes, but verify its content before using it.
    if cache:
        for candidate in cache.glob(hashlib.sha256(data).hexdigest() + "-zopfli-*.deflate"):
            if candidate.stat().st_size < len(encoded):
                alternative = candidate.read_bytes()
                if zlib.decompress(alternative, -15) != data:
                    raise ValueError(f"Cached DEFLATE round-trip failed: {name}")
                encoded = alternative
    if zlib.decompress(encoded, -15) != data:
        raise ValueError(f"DEFLATE round-trip failed: {name}")
    return name, encoded if len(encoded) < len(original) else original


def optimize(source, target, iterations=5, workers=2, cache=None):
    if source.resolve() == target.resolve():
        raise ValueError("Source and output must differ")
    if cache:
        cache.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(source) as archive, source.open("rb") as stream:
        entries = archive.infolist()
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError("Duplicate ZIP entry names")
        if any(n.upper().endswith((".SF", ".RSA", ".DSA", ".EC")) and
               n.upper().startswith("META-INF/") for n in names):
            raise ValueError("Remove old JAR signatures before optimizing")
        original = {}
        jobs = []
        for entry in entries:
            if entry.flag_bits & 1 or entry.file_size >= 0xFFFFFFFF:
                raise ValueError("Encrypted/ZIP64 entries are not supported")
            stream.seek(entry.header_offset)
            header = stream.read(30)
            name_size, extra_size = struct.unpack_from("<HH", header, 26)
            stream.seek(name_size + extra_size, 1)
            encoded = stream.read(entry.compress_size)
            original[entry.filename] = encoded
            if entry.compress_type == zipfile.ZIP_DEFLATED and entry.file_size >= 1024:
                jobs.append((entry.filename, archive.read(entry), encoded, iterations, cache))
        optimized = {}
        with ProcessPoolExecutor(max_workers=workers) as pool:
            futures = [pool.submit(recompress, job) for job in jobs]
            for future in as_completed(futures):
                name, encoded = future.result()
                optimized[name] = encoded
                if len(original[name]) - len(encoded) >= 1000:
                    print(f"{name}: {len(original[name]):,} -> {len(encoded):,} bytes", flush=True)

        # ZipFile emits the central directory. Write already-compressed streams
        # directly so entries with no improvement retain the original stream.
        with zipfile.ZipFile(target, "w", allowZip64=False) as output:
            output.comment = archive.comment
            for entry in entries:
                info = copy.copy(entry)
                encoded = optimized.get(entry.filename, original[entry.filename])
                info.compress_size = len(encoded)
                info.flag_bits &= ~8  # Sizes/CRC are already known; no data descriptor.
                info.extra = b""  # zipalign regenerates alignment for stored entries.
                info.header_offset = output.fp.tell()
                output.fp.write(info.FileHeader(zip64=False))
                output.fp.write(encoded)
                output.filelist.append(info)
                output.NameToInfo[info.filename] = info
            output.start_dir = output.fp.tell()
            output._didModify = True
    verify(source, target)
    print(f"Unsigned ZIP: {source.stat().st_size:,} -> {target.stat().st_size:,} bytes", flush=True)


def verify(source, target):
    with zipfile.ZipFile(source) as before, zipfile.ZipFile(target) as after:
        if before.namelist() != after.namelist():
            raise ValueError("Entry list or ordering changed")
        for entry in before.infolist():
            other = after.getinfo(entry.filename)
            if (entry.compress_type != other.compress_type or
                    before.read(entry) != after.read(other)):
                raise ValueError(f"APK payload changed: {entry.filename}")
    print("Verified: all APK entries byte-identical after decompression", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--iterations", type=int, default=15)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--cache", type=Path)
    parser.add_argument("--module-dir", type=Path)
    parser.add_argument("--verify-only", action="store_true")
    args = parser.parse_args()
    if args.module_dir:
        sys.path.insert(0, str(args.module_dir.resolve()))
    if args.verify_only:
        verify(args.source, args.output)
    else:
        optimize(args.source, args.output, args.iterations, args.workers, args.cache)


if __name__ == "__main__":
    main()
