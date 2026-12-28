#!/usr/bin/env python3
"""Shade gomobile's go package and libgojni for a third, IPtProxy AAR.

Based on the ELF hash-table-aware Mozilla shad­er in ci-build.yml. Output is
written atomically only after the native and Java contract checks pass.
"""
import os, sys, zipfile, struct, traceback, tempfile, shutil
psiphon = "--psiphon" in sys.argv
if psiphon:
    sys.argv.remove("--psiphon")
namespace = "px" if psiphon else "pt"
prefix = ("Java_" + namespace + "_").encode()
package = (namespace + "/").encode()
library = b"psigo" if psiphon else b"ptpgo"
so_name = "lib" + library.decode() + ".so"
summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
def summary(msg):
    if summary_path:
        with open(summary_path, "a") as f:
            f.write(msg + "\n")
def elf_gnu_hash(name):
    h = 5381
    for c in name:
        h = ((h * 33) + c) & 0xFFFFFFFF
    return h

def elf_sysv_hash(name):
    h = 0
    for c in name:
        h = (h << 4) + c
        g = h & 0xF0000000
        if g:
            h ^= g >> 24
        h &= ~g
        h &= 0xFFFFFFFF
    return h

def elf_parse(data):
    # little-endian NDK .so (ELF32/ELF64): locate PT_DYNAMIC, dynsym,
    # strtab and both hash tables; vaddr -> file offset via PT_LOAD.
    assert data[:4] == b'\x7fELF' and data[5] == 1, 'not a little-endian ELF'
    is64 = data[4] == 2
    if is64:
        e_phoff, = struct.unpack_from('<Q', data, 32)
        e_shoff, = struct.unpack_from('<Q', data, 40)
        e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx = struct.unpack_from('<HHHHH', data, 54)
    else:
        e_phoff, = struct.unpack_from('<I', data, 28)
        e_shoff, = struct.unpack_from('<I', data, 32)
        e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx = struct.unpack_from('<HHHHH', data, 42)
    loads, dyn = [], None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        if is64:
            p_type, p_flags, p_offset, p_vaddr, _, p_filesz, _, _ = struct.unpack_from('<IIQQQQQQ', data, off)
        else:
            p_type, p_offset, p_vaddr, _, p_filesz, _, _, _ = struct.unpack_from('<IIIIIIII', data, off)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dyn = (p_offset, p_filesz)
    assert dyn, 'no PT_DYNAMIC'

    def v2o(v):
        for va, fo, fs in loads:
            if va <= v < va + fs:
                return fo + (v - va)
        raise ValueError('vaddr not in PT_LOAD: %x' % v)

    tags = {}
    o, end = dyn[0], dyn[0] + dyn[1]
    while o < end:
        if is64:
            tag, val = struct.unpack_from('<QQ', data, o)
        else:
            tag, val = struct.unpack_from('<II', data, o)
        if tag == 0:
            break
        tags.setdefault(tag, val)
        o += 16 if is64 else 8
    nsyms = None
    shoff_limit = min(e_shoff + max(e_shnum, 0) * e_shentsize, len(data))
    for i in range(e_shnum):
        soff = e_shoff + i * e_shentsize
        if soff + e_shentsize > shoff_limit:
            break
        if is64:
            _, sh_type, _, _, sh_offset, sh_size, _, _, _, sh_entsize = struct.unpack_from('<IIQQQQIIQQ', data, soff)
        else:
            _, sh_type, _, _, sh_offset, sh_size, _, _, _, sh_entsize = struct.unpack_from('<IIIIIIIIII', data, soff)
        if sh_type == 11 and sh_entsize:
            nsyms = sh_size // sh_entsize
    if not nsyms:
        # no usable section headers: SysV nchain == dynsym count
        if 4 in tags:
            nsyms = struct.unpack_from('<I', data, v2o(tags[4]) + 4)[0]
    assert nsyms, 'cannot determine dynsym count'
    return is64, v2o, tags, nsyms

def elf_names(data, is64, v2o, tags, nsyms):
    strtab = v2o(tags[5])
    symtab = v2o(tags[6])
    syment = tags.get(11, 24 if is64 else 16)
    out = []
    for i in range(nsyms):
        st_name, = struct.unpack_from('<I', data, symtab + i * syment)
        e = data.index(0, strtab + st_name)
        out.append(bytes(data[strtab + st_name:e]))
    return out

def elf_convert_hash_tables(path):
    # GNU hash chains are implicit in .dynsym ORDER (same-bucket symbols
    # must sit in one contiguous run), so a renamed symbol whose bucket
    # changed can never be represented there — dlsym would keep missing
    # it even with rebuilt chain bytes. SysV DT_HASH has explicit
    # next-index chains and no ordering constraint, so: write a SysV
    # table over the .gnu.hash region and flip the DT_GNU_HASH dynamic
    # entry to DT_HASH (same vaddr). bionic then takes its
    # needs_sysv_lookup() path; a pre-existing DT_HASH is rebuilt too.
    data = bytearray(open(path, 'rb').read())
    is64, v2o, tags, nsyms = elf_parse(data)
    names = elf_names(data, is64, v2o, tags, nsyms)
    if 0x6FFFFEF5 in tags:
        g = v2o(tags[0x6FFFFEF5])
        nbuckets, symoffset, bloom_size, bloom_shift = struct.unpack_from('<IIII', data, g)
        word = 8 if is64 else 4
        gnu_size = 16 + bloom_size * word + nbuckets * 4 + (nsyms - symoffset) * 4
        nbucket = (gnu_size - 8) // 4 - nsyms
        if nbucket < 1:
            return ['%s: .gnu.hash region too small for SysV table (%d bytes, %d syms)' % (path, gnu_size, nsyms)]
        buckets = [0] * nbucket
        chains = [0] * nsyms
        for i in range(1, nsyms):
            h = elf_sysv_hash(names[i])
            b = h % nbucket
            chains[i] = buckets[b]
            buckets[b] = i
        struct.pack_into('<II', data, g, nbucket, nsyms)
        for i, v in enumerate(buckets):
            struct.pack_into('<I', data, g + 8 + i * 4, v)
        for i, v in enumerate(chains):
            struct.pack_into('<I', data, g + 8 + nbucket * 4 + i * 4, v)
        # flip DT_GNU_HASH -> DT_HASH (d_un keeps pointing at the table)
        if is64:
            e_phoff, = struct.unpack_from('<Q', data, 32)
            e_phentsize, e_phnum = struct.unpack_from('<HH', data, 54)
        else:
            e_phoff, = struct.unpack_from('<I', data, 28)
            e_phentsize, e_phnum = struct.unpack_from('<HH', data, 42)
        flipped = False
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            if is64:
                p_type, _, p_offset, _, _, p_filesz, _, _ = struct.unpack_from('<IIQQQQQQ', data, off)
            else:
                p_type, p_offset, _, _, p_filesz, _, _, _ = struct.unpack_from('<IIIIIIII', data, off)
            if p_type != 2:
                continue
            o, end = p_offset, p_offset + p_filesz
            while o < end:
                tag, val = struct.unpack_from('<QQ' if is64 else '<II', data, o)
                if tag == 0:
                    break
                if tag == 0x6FFFFEF5:
                    struct.pack_into('<Q' if is64 else '<I', data, o, 4)
                    flipped = True
                    break
                o += 16 if is64 else 8
        if not flipped:
            return ['%s: DT_GNU_HASH dynamic entry not found to flip' % path]
    if 4 in tags:
        # rebuild a pre-existing SysV table in place (covers libs that
        # shipped with both styles; its vaddr differs from the converted
        # region and both must be valid).
        if tags[4] != tags.get(0x6FFFFEF5, tags[4]):
            ho = v2o(tags[4])
            nbucket, nchain = struct.unpack_from('<II', data, ho)
            buckets = [0] * nbucket
            chains = [0] * nchain
            for i in range(1, nsyms):
                h = elf_sysv_hash(names[i])
                b = h % nbucket
                chains[i] = buckets[b]
                buckets[b] = i
            for i, v in enumerate(buckets):
                struct.pack_into('<I', data, ho + 8 + i * 4, v)
            for i, v in enumerate(chains):
                struct.pack_into('<I', data, ho + 8 + nbucket * 4 + i * 4, v)
    open(path, 'wb').write(data)
    return []

def elf_dlsym(path, target):
    data = open(path, 'rb').read()
    is64, v2o, tags, nsyms = elf_parse(bytearray(data))
    names = elf_names(bytearray(data), is64, v2o, tags, nsyms)
    if 0x6FFFFEF5 in tags:
        g = v2o(tags[0x6FFFFEF5])
        nbuckets, symoffset, bloom_size, bloom_shift = struct.unpack_from('<IIII', data, g)
        word = 8 if is64 else 4
        bloom_off = g + 16
        buckets_off = bloom_off + bloom_size * word
        chains_off = buckets_off + nbuckets * 4
        h = elf_gnu_hash(target)
        wb = (h // (word * 8)) % bloom_size
        w, = struct.unpack_from('<Q' if is64 else '<I', data, bloom_off + wb * word)
        mask = (1 << (h % (word * 8))) | (1 << ((h >> bloom_shift) % (word * 8)))
        if w & mask:
            i, = struct.unpack_from('<I', data, buckets_off + (h % nbuckets) * 4)
            while i != 0 and i >= symoffset:
                hc, = struct.unpack_from('<I', data, chains_off + (i - symoffset) * 4)
                if (hc | 1) == (h | 1) and names[i] == target:
                    return True
                if hc & 1:
                    break
                i += 1
    if 4 in tags:
        ho = v2o(tags[4])
        nbucket, nchain = struct.unpack_from('<II', data, ho)
        b_off = ho + 8
        c_off = b_off + nbucket * 4
        i, = struct.unpack_from('<I', data, b_off + (elf_sysv_hash(target) % nbucket) * 4)
        while i != 0:
            if names[i] == target:
                return True
            i, = struct.unpack_from('<I', data, c_off + i * 4)
        return False
    return False

def elf_verify(path):
    # every DEFINED dynsym must resolve via the rebuilt tables, and the
    # old unshaded JNI name must be gone.
    problems = []
    data = open(path, 'rb').read()
    is64, v2o, tags, nsyms = elf_parse(bytearray(data))
    symtab = v2o(tags[6])
    syment = tags.get(11, 24 if is64 else 16)
    names = elf_names(bytearray(data), is64, v2o, tags, nsyms)
    miss = []
    for i in range(nsyms):
        shndx, = struct.unpack_from('<H', data, symtab + i * syment + (6 if is64 else 14))
        if shndx == 0 or not names[i]:
            continue  # undefined import: not this object's to resolve
        if not elf_dlsym(path, names[i]):
            miss.append(names[i].decode('latin1'))
    if miss:
        problems.append('%s: dlsym miss after hash rebuild: %s' % (path, miss[:8]))
    if elf_dlsym(path, b'Java_go_Seq_init'):
        problems.append('%s: old Java_go_Seq_init still resolvable' % path)
    if (prefix + b'Seq_init') in names and not elf_dlsym(path, (prefix + b'Seq_init')):
        problems.append('%s: Java_pt_Seq_init NOT resolvable after hash conversion' % path)
    return problems

if len(sys.argv) != 3:
    sys.exit("usage: shade-iptproxy-aar.py INPUT.aar OUTPUT.aar")
input_aar = os.path.abspath(sys.argv[1])
output_aar = os.path.abspath(sys.argv[2])
if input_aar == output_aar:
    sys.exit("Input and output must be different files")
workspace_context = tempfile.TemporaryDirectory(prefix="aimobix-iptproxy-")
workspace = workspace_context.name
output_tmp = output_aar + ".tmp"

try:
    problems = []
    aar = input_aar
    with zipfile.ZipFile(aar) as z:
        names = z.namelist()
    summary("### IPtProxy AAR layout (%d entries)\n```\n%s\n```" % (len(names), "\n".join(names[:80])))
    tmp = os.path.join(workspace, "extracted")
    with zipfile.ZipFile(aar) as z:
        for name in z.namelist():
            target = os.path.realpath(os.path.join(tmp, name))
            if not target.startswith(os.path.realpath(tmp) + os.sep):
                raise ValueError("unsafe AAR entry: " + name)
        z.extractall(tmp)

    # Consumer rules are normally at AAR root, not inside classes.jar. Leaving
    # the old package here lets R8 strip JNI-bound support classes in release.
    for rules_name in ("proguard.txt", "consumer-rules.pro"):
        rules = os.path.join(tmp, rules_name)
        if os.path.isfile(rules):
            with open(rules, "rb") as f:
                data = f.read()
            data = data.replace(b" go.**", (" " + namespace + ".**").encode())
            with open(rules, "wb") as f:
                f.write(data)

    # Always retain the dynamically bound runtime and the generated PT API.
    with open(os.path.join(tmp, "proguard.txt"), "ab") as f:
        for path in ([namespace, "psi", "ca.psiphon"] if psiphon else [namespace, "IPtProxy"]):
            f.write(f"\n-keep class {path}.** {{ *; }}\n-keep interface {path}.** {{ *; }}\n".encode())

    # 1) Native libs: gomobile writes them under jni/<abi>/ (AGP normalizes
    #    to lib/ at merge time, which is why both aars collided there).
    renamed_abis = []
    for base in ("jni", "lib"):
        d = os.path.join(tmp, base)
        if not os.path.isdir(d):
            continue
        for abi in sorted(os.listdir(d)):
            src = os.path.join(d, abi, "libgojni.so")
            if os.path.exists(src):
                os.rename(src, os.path.join(d, abi, so_name))
                renamed_abis.append(base + "/" + abi)

    # 2) classes.jar: package `go` (gobind support class go.Seq) is
    #    identical in every gomobile aar -> rename ours to `pt`;
    #    rewrite descriptors, loadLibrary("gojni"), and the proguard rule.
    cj = os.path.join(tmp, "classes.jar")
    with zipfile.ZipFile(cj) as z:
        entries = [(n, z.read(n)) for n in z.namelist()]
    gojni_classes, renamed_classes = [], []
    out_entries = []
    for name, data in entries:
        if name.startswith("go/"):
            name = namespace + "/" + name[3:]
            renamed_classes.append(name)
        if name.endswith(".class"):
            if b"gojni" in data:
                gojni_classes.append(name)
                data = data.replace(b"gojni", library)
            # whole package: go/Seq, go/Universe, go/Universe$proxy...
            data = data.replace(b"go/", package)
            if b"gojni" in data:
                problems.append("class %s still references gojni after shade" % name)
            if b"go/" in data:
                problems.append("class %s still references go/ after shade" % name)
        elif name == "proguard.txt":
            data = data.replace(b" go.**", (" " + namespace + ".**").encode())
            if ("class " + namespace + ".").encode() not in data:
                problems.append("proguard.txt has no pt keep rule after shade")
        out_entries.append((name, data))
    seq_cls = [(n, d) for n, d in out_entries if n == namespace + "/Seq.class"]
    if not seq_cls:
        problems.append("pt/Seq.class missing after shade")
    elif library not in seq_cls[0][1]:
        problems.append("pt/Seq.class does not call loadLibrary(ptpgo)")
    with zipfile.ZipFile(cj, "w", zipfile.ZIP_DEFLATED) as z:
        for name, data in out_entries:
            z.writestr(name, data)

    # 3) Patch the .so's JNI-facing strings to the new names
    #    (same-length byte swaps keep ELF structures valid).
    so_patched = 0
    for base in ("jni", "lib"):
        d = os.path.join(tmp, base)
        if not os.path.isdir(d):
            continue
        for abi in sorted(os.listdir(d)):
            sp = os.path.join(d, abi, so_name)
            if not os.path.exists(sp):
                continue
            with open(sp, "rb") as f:
                b = f.read()
            if b"Java_go_Seq_init" not in b:
                problems.append("PRE: %s has no Java_go_Seq_init (gomobile export layout changed?)" % sp)
            nb = b.replace(b"Java_go_", prefix)
            nb = nb.replace(b"go/", package)
            nb = nb.replace(b"gojni", library)
            if (prefix + b"Seq_init") not in nb:
                problems.append("POST: %s lost Java_pt_Seq_init after shade" % sp)
            if b"Java_go_" in nb:
                problems.append("POST: %s still exports Java_go_*" % sp)
            if (prefix + b"Universe__1init") not in nb:
                problems.append("POST: %s lost Java_pt_Universe__1init after shade" % sp)
            with open(sp, "wb") as f:
                f.write(nb)
            problems.extend(elf_convert_hash_tables(sp))
            problems.extend(elf_verify(sp))
            so_patched += 1

    # 4) Repackage
    with zipfile.ZipFile(output_tmp, "w", zipfile.ZIP_DEFLATED) as z:
        for root, _, files in os.walk(tmp):
            for f in files:
                fp = os.path.join(root, f)
                z.write(fp, os.path.relpath(fp, tmp))

    report = "shaded: abis=%s so_patched=%d gojni_classes=%s renamed_go_classes=%d" % (
        renamed_abis, so_patched, gojni_classes, len(renamed_classes))
    summary(report)
    print("::notice::" + report)
    required_abis = {"arm64-v8a", "armeabi-v7a"}
    available_abis = {entry.split("/", 1)[1] for entry in renamed_abis}
    if not required_abis.issubset(available_abis):
        problems.append("missing required ARM ABIs: %s (so entries: %s)" % (sorted(required_abis - available_abis), [n for n in names if n.endswith(".so")][:8]))
    if not gojni_classes:
        problems.append("no class referenced loadLibrary gojni; classes=%s" % [n for n, _ in entries if n.endswith(".class")][:60])
    if so_patched != len(renamed_abis):
        problems.append("patched %d of %d renamed .so files" % (so_patched, len(renamed_abis)))
    if problems:
        msg = "; ".join(problems)
        summary("PROBLEMS: " + msg)
        print("::error::shade IPtProxy AAR checks failed%0A" + msg.replace("\n", "%0A"))
        sys.exit(1)
    os.replace(output_tmp, output_aar)
except SystemExit:
    raise
except Exception:
    tb = traceback.format_exc()
    summary("```traceback\n%s\n```" % tb)
    print("::error::shade IPtProxy AAR failed%0A" + tb.replace("\n", "%0A"))
    sys.exit(1)
finally:
    workspace_context.cleanup()
    if os.path.exists(output_tmp):
        os.unlink(output_tmp)
