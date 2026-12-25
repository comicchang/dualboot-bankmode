/*
 * ksu_dual_init.c — 单槽 KernelSU-Next LKM 两阶段早启分流器（零常驻、零策略修改）
 *
 * 工作原理：
 *   阶段 1（PID 1，init_boot ramdisk 中的 /init）：
 *     1. 在 /data 挂载临时 tmpfs（不带 MS_NOEXEC），放入自身（/data/ksudual_s2）、
 *        /data/kernelsu.ko 与 /data/ksu_config。
 *     2. 复制 /init.real -> /init.s1，仅替换唯一的 "\0/system/bin/init\0"（17 字节）
 *        为同长度的 "\0/data/ksudual_s2\0"。
 *     3. execve("/init.s1") 运行官方原版 first_stage_init：
 *        由原版 init 加载全部首阶段驱动（含 xr_ufs.ko）、挂载 /metadata（rw f2fs）
 *        与 /system，并通过 SwitchRoot 的 MS_MOVE 将 /data tmpfs 移至新根 /data。
 *     4. 若阶段 1 任一步失败，立即清理并回退 execve("/init.real") 尽量保持可启动。
 *
 *   阶段 2（PID 1，SwitchRoot 之后、selinux_setup 之前，argv[1] == "selinux_setup"）：
 *     1. 检查 /metadata/ksudual_bank_once：
 *        - 精确为普通文件且 unlink() 成功（并 fsync(/metadata) + sync()）：
 *          进入一次性纯净银行模式，跳过加载 kernelsu.ko，不写入任何诊断/状态文件。
 *          因标志已在本次启动消费删除，下次正常重启自动回到工作模式（免电脑/ADB/Root）。
 *        - 若标志存在但 unlink() 失败：拒绝进入无 Root 银行态（避免把用户锁死在无 Root 态），
 *          回退加载工作模式并记录 /metadata/ksudual_last_error。
 *        - 不存在（ENOENT）：进入默认工作模式：
 *          a) 读取 /data/ksu_config 与 /data/kernelsu.ko；
 *          b) 与官方 ksuinit 一致：临时置 /proc/sys/kernel/kptr_restrict=0，
 *             读取 /proc/kallsyms 将 .symtab 中全部 SHN_UNDEF 符号解析并改写为
 *             SHN_ABS + 运行时地址，随后立即恢复 kptr_restrict；
 *          c) 按 uname().release 重写 .modinfo vermagic（带 /dev/kmsg 兜底重试）；
 *          d) 调用 init_module() 加载 kernelsu.ko；成功则清除 /metadata/ksudual_last_error，
 *             失败则写入 /metadata/ksudual_last_error 供排查并继续启动原版 init。
 *     2. 删除 /data 下全部暂存文件，chdir("/")，umount2("/data", MNT_DETACH)。
 *        随后 execve("/system/bin/init", ["/system/bin/init", "selinux_setup", ...])。
 *        execve 完成瞬间内核释放已删除的可执行文件引用，分离的 tmpfs 自动销毁。
 */

#define _GNU_SOURCE
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <unistd.h>

#define PATH_SELF_RAMDISK    "/init"
#define PATH_INIT_REAL       "/init.real"
#define PATH_INIT_STAGE1     "/init.s1"
#define PATH_KSU_KO_RAMDISK  "/kernelsu.ko"
#define PATH_KSU_CFG_RAMDISK "/ksu_config"

#define PATH_STAGE_DIR       "/data"
#define PATH_STAGE2_BIN      "/data/ksudual_s2"
#define PATH_STAGE2_KO       "/data/kernelsu.ko"
#define PATH_STAGE2_CFG      "/data/ksu_config"

#define PATH_SYSTEM_INIT     "/system/bin/init"
#define PATH_METADATA_DIR    "/metadata"
#define PATH_BANK_ONCE_FLAG  "/metadata/ksudual_bank_once"
#define PATH_LAST_ERROR      "/metadata/ksudual_last_error"

#define PATH_KPTR_RESTRICT   "/proc/sys/kernel/kptr_restrict"
#define PATH_KALLSYMS        "/proc/kallsyms"

/* 强制编译期校验替换串长度完全一致（含末尾 NUL，共 17 字节） */
_Static_assert(sizeof(PATH_SYSTEM_INIT) == sizeof(PATH_STAGE2_BIN),
               "PATH_STAGE2_BIN must match PATH_SYSTEM_INIT length");

static int g_kmsg_fd = -1;

static void klog_open(void) {
    if (g_kmsg_fd >= 0) {
        return;
    }
    g_kmsg_fd = open("/dev/kmsg", O_WRONLY | O_CLOEXEC);
}

static void klog_close(void) {
    if (g_kmsg_fd >= 0) {
        close(g_kmsg_fd);
        g_kmsg_fd = -1;
    }
}

static void klog(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    int prefix = snprintf(buf, sizeof(buf), "<6>ksudual: ");
    if (prefix < 0 || (size_t)prefix >= sizeof(buf)) {
        return;
    }
    va_start(ap, fmt);
    int n = vsnprintf(buf + prefix, sizeof(buf) - (size_t)prefix - 1, fmt, ap);
    va_end(ap);
    if (n < 0) {
        return;
    }
    size_t total = (size_t)prefix + (size_t)n;
    if (total >= sizeof(buf) - 1) {
        total = sizeof(buf) - 2;
    }
    buf[total++] = '\n';
    if (g_kmsg_fd >= 0) {
        ssize_t ignored = write(g_kmsg_fd, buf, total);
        (void)ignored;
    }
}

static int write_all(int fd, const uint8_t *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        off += (size_t)n;
    }
    return 0;
}

static void sync_metadata_dir(void) {
    int dir_fd = open(PATH_METADATA_DIR, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir_fd >= 0) {
        if (fsync(dir_fd) != 0) {
            klog("fsync(%s) failed: errno=%d", PATH_METADATA_DIR, errno);
        }
        close(dir_fd);
    } else {
        klog("open(%s) for fsync failed: errno=%d", PATH_METADATA_DIR, errno);
    }
    sync();
}

/* 仅在故障分支记录诊断信息；正常银行态绝不写入任何文件 */
static void record_last_error(const char *fmt, ...) {
    char buf[384];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf) - 1, fmt, ap);
    va_end(ap);
    if (n <= 0) {
        return;
    }
    size_t len = (size_t)n;
    if (len >= sizeof(buf) - 1) {
        len = sizeof(buf) - 2;
    }
    buf[len++] = '\n';
    int fd = open(PATH_LAST_ERROR, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd >= 0) {
        (void)write_all(fd, (const uint8_t *)buf, len);
        (void)fsync(fd);
        close(fd);
        sync_metadata_dir();
    }
}

static void clear_last_error(void) {
    if (unlink(PATH_LAST_ERROR) == 0) {
        sync_metadata_dir();
    }
}

static uint8_t *read_file_all(const char *path, size_t *out_len) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return NULL;
    }
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size < 0 || st.st_size > (64L * 1024 * 1024)) {
        close(fd);
        return NULL;
    }
    size_t sz = (size_t)st.st_size;
    uint8_t *buf = malloc(sz + 1);
    if (!buf) {
        close(fd);
        return NULL;
    }
    size_t off = 0;
    while (off < sz) {
        ssize_t n = read(fd, buf + off, sz - off);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            free(buf);
            close(fd);
            return NULL;
        }
        if (n == 0) {
            break;
        }
        off += (size_t)n;
    }
    close(fd);
    if (off != sz) {
        free(buf);
        return NULL;
    }
    buf[sz] = 0;
    *out_len = sz;
    return buf;
}

static int copy_file_mode(const char *src, const char *dst, mode_t mode) {
    int in_fd = open(src, O_RDONLY | O_CLOEXEC);
    if (in_fd < 0) {
        return -1;
    }
    int out_fd = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (out_fd < 0) {
        close(in_fd);
        return -1;
    }
    uint8_t buf[65536];
    for (;;) {
        ssize_t n = read(in_fd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            close(in_fd);
            close(out_fd);
            unlink(dst);
            return -1;
        }
        if (n == 0) {
            break;
        }
        if (write_all(out_fd, buf, (size_t)n) != 0) {
            close(in_fd);
            close(out_fd);
            unlink(dst);
            return -1;
        }
    }
    if (fchmod(out_fd, mode) != 0) {
        close(in_fd);
        close(out_fd);
        unlink(dst);
        return -1;
    }
    close(in_fd);
    close(out_fd);
    return 0;
}

/*
 * 将 init.real 中唯一的独立 C 字符串 "\0/system/bin/init\0" 替换为
 * "\0/data/ksudual_s2\0"（要求全文件恰好命中 1 次，否则拒绝补丁并返回失败）。
 */
static int patch_init_real_to(const char *src, const char *dst, mode_t mode) {
    size_t len = 0;
    uint8_t *buf = read_file_all(src, &len);
    if (!buf) {
        return -1;
    }

    const size_t needle_len = sizeof(PATH_SYSTEM_INIT); /* 含末尾 NUL: 17 字节 */
    int hits = 0;
    size_t hit_off = 0;
    for (size_t i = 1; i + needle_len <= len; i++) {
        if (buf[i - 1] == '\0' && memcmp(buf + i, PATH_SYSTEM_INIT, needle_len) == 0) {
            hits++;
            hit_off = i;
        }
    }
    if (hits != 1) {
        free(buf);
        errno = EINVAL;
        return -1;
    }

    memcpy(buf + hit_off, PATH_STAGE2_BIN, needle_len);

    int out_fd = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (out_fd < 0) {
        free(buf);
        return -1;
    }
    int rc = write_all(out_fd, buf, len);
    if (rc == 0) {
        rc = fchmod(out_fd, mode);
    }
    close(out_fd);
    free(buf);
    if (rc != 0) {
        unlink(dst);
        return -1;
    }
    return 0;
}

/*
 * 解析 ksu_config（每行 key=value，忽略空行和 # 注释），拼接为空格分隔的内核模块参数串。
 */
static void parse_ksu_config(const char *cfg_path, char *out, size_t out_cap) {
    out[0] = '\0';
    size_t len = 0;
    uint8_t *raw = read_file_all(cfg_path, &len);
    if (!raw) {
        return;
    }
    size_t pos = 0;
    char *p = (char *)raw;
    while (*p) {
        char *line = p;
        char *nl = strchr(p, '\n');
        if (nl) {
            *nl = '\0';
            p = nl + 1;
        } else {
            p += strlen(p);
        }
        while (*line == ' ' || *line == '\t' || *line == '\r') {
            line++;
        }
        size_t l = strlen(line);
        while (l > 0 && (line[l - 1] == ' ' || line[l - 1] == '\t' || line[l - 1] == '\r')) {
            line[--l] = '\0';
        }
        if (l == 0 || line[0] == '#') {
            continue;
        }
        if (pos > 0) {
            if (pos + 1 >= out_cap) {
                break;
            }
            out[pos++] = ' ';
        }
        if (pos + l >= out_cap) {
            break;
        }
        memcpy(out + pos, line, l);
        pos += l;
        out[pos] = '\0';
    }
    free(raw);
}

/*
 * 对齐官方 ksuinit：解析 kallsyms，将 ELF64 .ko 的 .symtab 中全部 SHN_UNDEF 符号
 * 改写为 SHN_ABS + 内核运行时地址（解决 GKI 下非 EXPORT_SYMBOL 的内部符号解析）。
 */
struct undef_sym_ref {
    const char *name;
    size_t sym_idx;
    int resolved;
};

static int cmp_undef_sym_ref(const void *a, const void *b) {
    const struct undef_sym_ref *sa = (const struct undef_sym_ref *)a;
    const struct undef_sym_ref *sb = (const struct undef_sym_ref *)b;
    return strcmp(sa->name, sb->name);
}

static int cmp_name_to_ref(const void *key, const void *elem) {
    const char *name = (const char *)key;
    const struct undef_sym_ref *ref = (const struct undef_sym_ref *)elem;
    return strcmp(name, ref->name);
}

struct ksym_patch_stats {
    size_t total_undef;
    size_t resolved;
    size_t unresolved;
    int already_loaded;
};

static int write_small_text(const char *path, const char *text) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) {
        return -1;
    }
    int rc = write_all(fd, (const uint8_t *)text, strlen(text));
    close(fd);
    return rc;
}

/*
 * 读取 procfs/sysfs 等虚拟小文件（其 fstat().st_size 恒为 0，必须直接 read 至 EOF）。
 */
static ssize_t read_small_proc_text(const char *path, char *out, size_t out_cap) {
    if (out_cap < 2) {
        return -1;
    }
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return -1;
    }
    size_t off = 0;
    while (off + 1 < out_cap) {
        ssize_t n = read(fd, out + off, out_cap - 1 - off);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            close(fd);
            return -1;
        }
        if (n == 0) {
            break;
        }
        off += (size_t)n;
    }
    close(fd);
    out[off] = '\0';
    return (ssize_t)off;
}

static int patch_ko_kallsyms(uint8_t *buf, size_t len, const char *kallsyms_path,
                             int toggle_kptr, struct ksym_patch_stats *stats) {
    memset(stats, 0, sizeof(*stats));
    if (len < sizeof(Elf64_Ehdr)) {
        return -1;
    }
    Elf64_Ehdr *ehdr = (Elf64_Ehdr *)buf;
    if (memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0 ||
        ehdr->e_ident[EI_CLASS] != ELFCLASS64 ||
        ehdr->e_shentsize != sizeof(Elf64_Shdr) ||
        ehdr->e_shnum == 0) {
        return -1;
    }
    uint64_t sh_table_size = (uint64_t)ehdr->e_shnum * sizeof(Elf64_Shdr);
    if (ehdr->e_shoff > len || sh_table_size > len - ehdr->e_shoff) {
        return -1;
    }
    Elf64_Shdr *shdrs = (Elf64_Shdr *)(buf + ehdr->e_shoff);

    int symtab_idx = -1;
    for (uint16_t i = 0; i < ehdr->e_shnum; i++) {
        if (shdrs[i].sh_type == SHT_SYMTAB) {
            symtab_idx = (int)i;
            break;
        }
    }
    if (symtab_idx < 0) {
        return -1;
    }

    Elf64_Shdr *sym_sh = &shdrs[symtab_idx];
    if (sym_sh->sh_entsize != sizeof(Elf64_Sym) ||
        sym_sh->sh_link >= ehdr->e_shnum ||
        sym_sh->sh_offset > len ||
        sym_sh->sh_size > len - sym_sh->sh_offset) {
        return -1;
    }
    Elf64_Shdr *str_sh = &shdrs[sym_sh->sh_link];
    if (str_sh->sh_offset > len || str_sh->sh_size > len - str_sh->sh_offset) {
        return -1;
    }

    Elf64_Sym *syms = (Elf64_Sym *)(buf + sym_sh->sh_offset);
    size_t sym_count = (size_t)(sym_sh->sh_size / sizeof(Elf64_Sym));
    const char *strtab = (const char *)(buf + str_sh->sh_offset);
    size_t strtab_sz = (size_t)str_sh->sh_size;

    struct undef_sym_ref *refs = calloc(sym_count > 0 ? sym_count : 1, sizeof(*refs));
    if (!refs) {
        return -1;
    }

    size_t n_undef = 0;
    for (size_t i = 0; i < sym_count; i++) {
        if (syms[i].st_shndx == SHN_UNDEF && syms[i].st_name != 0 && syms[i].st_name < strtab_sz) {
            const char *name = strtab + syms[i].st_name;
            size_t max_len = strtab_sz - syms[i].st_name;
            if (strnlen(name, max_len) < max_len && name[0] != '\0') {
                refs[n_undef].name = name;
                refs[n_undef].sym_idx = i;
                refs[n_undef].resolved = 0;
                n_undef++;
            }
        }
    }
    stats->total_undef = n_undef;
    if (n_undef == 0) {
        free(refs);
        return 0;
    }

    qsort(refs, n_undef, sizeof(*refs), cmp_undef_sym_ref);

    /* 临时解除 kptr_restrict 以获取真实内核符号地址，结束后强制恢复原值 */
    char orig_kptr[32];
    int changed_kptr = 0;
    if (toggle_kptr) {
        ssize_t klen = read_small_proc_text(PATH_KPTR_RESTRICT, orig_kptr, sizeof(orig_kptr));
        if (klen > 0) {
            if (orig_kptr[0] != '0') {
                if (write_small_text(PATH_KPTR_RESTRICT, "0\n") == 0) {
                    changed_kptr = 1;
                } else {
                    klog("write 0 to %s failed: errno=%d", PATH_KPTR_RESTRICT, errno);
                }
            }
        } else {
            klog("read %s failed (errno=%d), refusing blind overwrite", PATH_KPTR_RESTRICT, errno);
        }
    }

    FILE *fp = fopen(kallsyms_path, "r");
    if (!fp) {
        if (changed_kptr && write_small_text(PATH_KPTR_RESTRICT, orig_kptr) != 0) {
            klog("restore %s failed: errno=%d", PATH_KPTR_RESTRICT, errno);
            record_last_error("stage2: restore kptr_restrict failed errno=%d", errno);
        }
        free(refs);
        return -1;
    }

    char line[512];
    while (fgets(line, sizeof(line), fp) != NULL) {
        char *p = line;
        char *end = NULL;
        unsigned long long addr = strtoull(p, &end, 16);
        if (end == p || addr == 0) {
            continue;
        }
        while (*end == ' ' || *end == '\t') {
            end++;
        }
        if (*end == '\0') {
            continue;
        }
        /* 跳过单字符符号类型字段（T/t/D/d/B/b/R/r 等） */
        end++;
        while (*end == ' ' || *end == '\t') {
            end++;
        }
        char *sym_name = end;
        while (*end && *end != ' ' && *end != '\t' && *end != '\r' && *end != '\n') {
            end++;
        }
        if (end == sym_name) {
            continue;
        }
        *end = '\0';

        /* ksu_lsm_hook 位于常驻 .text，模块加载后持续可见（kernelsu_init 位于 .init.text 初始化后会被释放） */
        if (strcmp(sym_name, "ksu_lsm_hook") == 0 || strcmp(sym_name, "kernelsu_init") == 0) {
            stats->already_loaded = 1;
        }

        struct undef_sym_ref *hit = bsearch(sym_name, refs, n_undef, sizeof(*refs), cmp_name_to_ref);
        if (!hit) {
            continue;
        }
        /* 处理同名重复引用（向前向后扫相邻等值项） */
        size_t idx = (size_t)(hit - refs);
        while (idx > 0 && strcmp(refs[idx - 1].name, sym_name) == 0) {
            idx--;
        }
        for (; idx < n_undef && strcmp(refs[idx].name, sym_name) == 0; idx++) {
            if (!refs[idx].resolved) {
                syms[refs[idx].sym_idx].st_shndx = SHN_ABS;
                syms[refs[idx].sym_idx].st_value = (Elf64_Addr)addr;
                refs[idx].resolved = 1;
                stats->resolved++;
            }
        }
    }
    fclose(fp);

    if (changed_kptr) {
        if (write_small_text(PATH_KPTR_RESTRICT, orig_kptr) != 0) {
            klog("restore %s failed: errno=%d", PATH_KPTR_RESTRICT, errno);
            record_last_error("stage2: restore kptr_restrict failed errno=%d", errno);
        }
    }

    stats->unresolved = stats->total_undef - stats->resolved;
    if (stats->unresolved > 0) {
        int logged = 0;
        for (size_t i = 0; i < n_undef && logged < 5; i++) {
            if (!refs[i].resolved) {
                klog("kallsyms unresolved symbol: %s", refs[i].name);
                logged++;
            }
        }
    }

    free(refs);
    return 0;
}

/*
 * 在内存中重写 ELF64 .ko 的 .modinfo 节中的 vermagic= 条目。
 * 采用规范布局：将新 .modinfo 追加到末尾并同步把 Section Header Table 移至最末，
 * 仅更新 .modinfo 的 sh_offset/sh_size 与 ehdr->e_shoff，其他所有节偏移完全不变。
 */
static uint8_t *patch_ko_vermagic(const uint8_t *orig, size_t orig_len,
                                  const char *new_vermagic, size_t *out_len) {
    if (orig_len < sizeof(Elf64_Ehdr)) {
        return NULL;
    }
    const Elf64_Ehdr *ehdr = (const Elf64_Ehdr *)orig;
    if (memcmp(ehdr->e_ident, ELFMAG, SELFMAG) != 0 ||
        ehdr->e_ident[EI_CLASS] != ELFCLASS64 ||
        ehdr->e_shentsize != sizeof(Elf64_Shdr) ||
        ehdr->e_shnum == 0 ||
        ehdr->e_shstrndx >= ehdr->e_shnum) {
        return NULL;
    }
    uint64_t sh_table_size = (uint64_t)ehdr->e_shnum * sizeof(Elf64_Shdr);
    if (ehdr->e_shoff > orig_len || sh_table_size > orig_len - ehdr->e_shoff) {
        return NULL;
    }
    const Elf64_Shdr *shdrs = (const Elf64_Shdr *)(orig + ehdr->e_shoff);
    const Elf64_Shdr *shstr = &shdrs[ehdr->e_shstrndx];
    if (shstr->sh_offset > orig_len || shstr->sh_size > orig_len - shstr->sh_offset) {
        return NULL;
    }
    const char *shstrtab = (const char *)(orig + shstr->sh_offset);

    int modinfo_idx = -1;
    for (uint16_t i = 0; i < ehdr->e_shnum; i++) {
        if (shdrs[i].sh_name < shstr->sh_size) {
            const char *name = shstrtab + shdrs[i].sh_name;
            size_t max_name = (size_t)(shstr->sh_size - shdrs[i].sh_name);
            if (strnlen(name, max_name) == 8 && memcmp(name, ".modinfo", 8) == 0) {
                modinfo_idx = (int)i;
                break;
            }
        }
    }
    if (modinfo_idx < 0) {
        return NULL;
    }

    const Elf64_Shdr *mi = &shdrs[modinfo_idx];
    if (mi->sh_offset > orig_len || mi->sh_size > orig_len - mi->sh_offset) {
        return NULL;
    }

    const uint8_t *old_mi = orig + mi->sh_offset;
    size_t old_mi_len = (size_t)mi->sh_size;
    size_t new_vm_entry_len = strlen("vermagic=") + strlen(new_vermagic) + 1;
    uint8_t *new_mi = malloc(old_mi_len + new_vm_entry_len + 16);
    if (!new_mi) {
        return NULL;
    }

    size_t out_mi = 0;
    size_t cur = 0;
    int replaced = 0;
    while (cur < old_mi_len) {
        if (old_mi[cur] == '\0') {
            cur++;
            continue;
        }
        size_t end = cur;
        while (end < old_mi_len && old_mi[end] != '\0') {
            end++;
        }
        size_t item_len = end - cur;
        if (item_len >= 9 && memcmp(old_mi + cur, "vermagic=", 9) == 0) {
            if (!replaced) {
                memcpy(new_mi + out_mi, "vermagic=", 9);
                out_mi += 9;
                size_t vlen = strlen(new_vermagic);
                memcpy(new_mi + out_mi, new_vermagic, vlen);
                out_mi += vlen;
                new_mi[out_mi++] = '\0';
                replaced = 1;
            }
        } else {
            memcpy(new_mi + out_mi, old_mi + cur, item_len);
            out_mi += item_len;
            new_mi[out_mi++] = '\0';
        }
        cur = end + 1;
    }
    if (!replaced) {
        memcpy(new_mi + out_mi, "vermagic=", 9);
        out_mi += 9;
        size_t vlen = strlen(new_vermagic);
        memcpy(new_mi + out_mi, new_vermagic, vlen);
        out_mi += vlen;
        new_mi[out_mi++] = '\0';
    }

    size_t new_mi_off = (orig_len + 7u) & ~7u;
    size_t new_shoff = (new_mi_off + out_mi + 7u) & ~7u;
    size_t total_len = new_shoff + (size_t)sh_table_size;

    uint8_t *out = calloc(1, total_len);
    if (!out) {
        free(new_mi);
        return NULL;
    }
    memcpy(out, orig, orig_len);
    memcpy(out + new_mi_off, new_mi, out_mi);
    memcpy(out + new_shoff, orig + ehdr->e_shoff, (size_t)sh_table_size);
    free(new_mi);

    Elf64_Ehdr *out_ehdr = (Elf64_Ehdr *)out;
    out_ehdr->e_shoff = (Elf64_Off)new_shoff;

    Elf64_Shdr *out_shdrs = (Elf64_Shdr *)(out + new_shoff);
    out_shdrs[modinfo_idx].sh_offset = (Elf64_Off)new_mi_off;
    out_shdrs[modinfo_idx].sh_size = (Elf64_Xword)out_mi;

    *out_len = total_len;
    return out;
}

/*
 * 兜底：从 /dev/kmsg 中提取内核报错 "version magic '...' should be '<expected>'"。
 */
static int probe_vermagic_from_kmsg(char *out, size_t out_cap) {
    int fd = open("/dev/kmsg", O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        return -1;
    }
    int found = -1;
    char line[1024];
    for (int iter = 0; iter < 512; iter++) {
        ssize_t n = read(fd, line, sizeof(line) - 1);
        if (n <= 0) {
            if (n < 0 && errno == EPIPE) {
                continue;
            }
            break;
        }
        line[n] = '\0';
        const char *marker = "' should be '";
        char *p = strstr(line, marker);
        if (!p) {
            continue;
        }
        p += strlen(marker);
        char *q = strchr(p, '\'');
        if (!q || q == p) {
            continue;
        }
        size_t vlen = (size_t)(q - p);
        if (vlen < out_cap) {
            memcpy(out, p, vlen);
            out[vlen] = '\0';
            found = 0;
        }
    }
    close(fd);
    return found;
}

static void load_kernelsu_module(int preserve_last_err) {
    size_t ko_len = 0;
    uint8_t *ko_orig = read_file_all(PATH_STAGE2_KO, &ko_len);
    if (!ko_orig) {
        int e = errno;
        klog("read %s failed: errno=%d", PATH_STAGE2_KO, e);
        record_last_error("stage2: read kernelsu.ko failed errno=%d", e);
        return;
    }

    /* 第 1 步：解析 /proc/kallsyms，将 SHN_UNDEF 符号重定位为 SHN_ABS + 内核地址 */
    struct ksym_patch_stats kstats;
    if (patch_ko_kallsyms(ko_orig, ko_len, PATH_KALLSYMS, 1, &kstats) != 0) {
        int e = errno;
        klog("patch_ko_kallsyms failed: errno=%d", e);
        record_last_error("stage2: kallsyms patch failed errno=%d", e);
        free(ko_orig);
        return;
    }
    if (kstats.already_loaded) {
        klog("work mode: kernelsu already present in kallsyms, skip");
        if (!preserve_last_err) clear_last_error();
        free(ko_orig);
        return;
    }
    klog("kallsyms resolved %zu/%zu undef symbols (unresolved=%zu)",
         kstats.resolved, kstats.total_undef, kstats.unresolved);

    char params[512];
    parse_ksu_config(PATH_STAGE2_CFG, params, sizeof(params));

    /* 第 2 步：按 uname().release 构造标准 Android GKI arm64 vermagic */
    struct utsname uts;
    char vm[256];
    vm[0] = '\0';
    if (uname(&uts) == 0 && uts.release[0] != '\0') {
        snprintf(vm, sizeof(vm), "%s SMP preempt mod_unload modversions aarch64", uts.release);
    }

    size_t patched_len = 0;
    uint8_t *patched = NULL;
    if (vm[0] != '\0') {
        patched = patch_ko_vermagic(ko_orig, ko_len, vm, &patched_len);
    }

    const uint8_t *load_buf = patched ? patched : ko_orig;
    size_t load_len = patched ? patched_len : ko_len;

    long ret = syscall(SYS_init_module, load_buf, (unsigned long)load_len, params);
    if (ret == 0) {
        klog("work mode: kernelsu.ko loaded (params=\"%s\")", params);
        if (!preserve_last_err) clear_last_error();
        free(patched);
        free(ko_orig);
        return;
    }

    int err1 = errno;
    if (err1 == EEXIST) {
        klog("work mode: kernelsu.ko already loaded (EEXIST)");
        if (!preserve_last_err) clear_last_error();
        free(patched);
        free(ko_orig);
        return;
    }

    /* 第 3 步：若因 vermagic 后缀差异返回 ENOEXEC，从 /dev/kmsg 提取内核要求的准确 vermagic 重试 */
    if (err1 == ENOEXEC) {
        char req_vm[256];
        if (probe_vermagic_from_kmsg(req_vm, sizeof(req_vm)) == 0 && strcmp(req_vm, vm) != 0) {
            size_t retry_len = 0;
            uint8_t *retry_buf = patch_ko_vermagic(ko_orig, ko_len, req_vm, &retry_len);
            if (retry_buf) {
                ret = syscall(SYS_init_module, retry_buf, (unsigned long)retry_len, params);
                int err2 = errno;
                free(retry_buf);
                if (ret == 0) {
                    klog("work mode: kernelsu.ko loaded after kmsg vermagic retry");
                    if (!preserve_last_err) clear_last_error();
                    free(patched);
                    free(ko_orig);
                    return;
                }
                klog("work mode: init_module retry failed: errno=%d", err2);
                record_last_error("stage2: init_module retry failed errno=%d unresolved=%zu",
                                  err2, kstats.unresolved);
                free(patched);
                free(ko_orig);
                return;
            }
        }
    }

    klog("work mode: init_module failed (errno=%d, unresolved=%zu), continuing stock boot",
         err1, kstats.unresolved);
    record_last_error("stage2: init_module failed errno=%d unresolved=%zu", err1, kstats.unresolved);
    free(patched);
    free(ko_orig);
}

enum bank_flag_result {
    BANK_FLAG_ABSENT = 0,
    BANK_FLAG_CONSUMED = 1,
    BANK_FLAG_ERROR = -1,
};

/*
 * 严格一次性消费 /metadata/ksudual_bank_once：
 * - ENOENT -> BANK_FLAG_ABSENT（正常进工作模式）
 * - 命中普通文件且 unlink() 成功 -> fsync(/metadata) + sync() -> BANK_FLAG_CONSUMED
 * - lstat 非 ENOENT、非普通文件、或 unlink() 失败 -> BANK_FLAG_ERROR
 *   （拒绝进入无 Root 银行态，避免因无法删除标志而被永久锁死在无 Root 态）
 */
static enum bank_flag_result consume_bank_once_flag(const char *flag_path, const char *meta_dir) {
    struct stat st;
    if (lstat(flag_path, &st) != 0) {
        if (errno == ENOENT) {
            return BANK_FLAG_ABSENT;
        }
        klog("lstat(%s) unexpected error: errno=%d", flag_path, errno);
        return BANK_FLAG_ERROR;
    }
    if (!S_ISREG(st.st_mode)) {
        klog("%s is not a regular file (mode=0%o), refusing bank mode", flag_path, st.st_mode);
        return BANK_FLAG_ERROR;
    }
    if (unlink(flag_path) != 0) {
        klog("unlink(%s) failed: errno=%d, refusing unrooted bank mode to prevent lockout",
             flag_path, errno);
        return BANK_FLAG_ERROR;
    }
    int dir_fd = open(meta_dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir_fd >= 0) {
        if (fsync(dir_fd) != 0) {
            klog("fsync(%s) failed: errno=%d", meta_dir, errno);
        }
        close(dir_fd);
    }
    sync();
    return BANK_FLAG_CONSUMED;
}

static void cleanup_stage_tmpfs(void) {
    if (unlink(PATH_STAGE2_KO) != 0 && errno != ENOENT) {
        klog("unlink(%s) failed: errno=%d", PATH_STAGE2_KO, errno);
    }
    if (unlink(PATH_STAGE2_CFG) != 0 && errno != ENOENT) {
        klog("unlink(%s) failed: errno=%d", PATH_STAGE2_CFG, errno);
    }
    if (unlink(PATH_STAGE2_BIN) != 0 && errno != ENOENT) {
        klog("unlink(%s) failed: errno=%d", PATH_STAGE2_BIN, errno);
    }
    if (chdir("/") != 0) {
        klog("chdir(/) failed: errno=%d", errno);
    }
    if (umount2(PATH_STAGE_DIR, MNT_DETACH) != 0) {
        klog("umount2(%s, MNT_DETACH) failed: errno=%d", PATH_STAGE_DIR, errno);
    }
}

static int stage1_main(int argc, char **argv, char **envp) {
    (void)argc;
    /* 1. 准备 /data 临时 tmpfs（无 MS_NOEXEC，确保 SwitchRoot MS_MOVE 后可执行） */
    if (mkdir(PATH_STAGE_DIR, 0755) != 0 && errno != EEXIST) {
        goto fallback;
    }
    if (mount("tmpfs", PATH_STAGE_DIR, "tmpfs", 0, "mode=0755,uid=0,gid=0") != 0) {
        goto fallback;
    }
    if (copy_file_mode(PATH_SELF_RAMDISK, PATH_STAGE2_BIN, 0755) != 0) {
        goto fallback_umount;
    }
    if (copy_file_mode(PATH_KSU_KO_RAMDISK, PATH_STAGE2_KO, 0644) != 0) {
        goto fallback_umount;
    }
    /* ksu_config 缺失时允许继续（默认空参数） */
    (void)copy_file_mode(PATH_KSU_CFG_RAMDISK, PATH_STAGE2_CFG, 0644);

    if (patch_init_real_to(PATH_INIT_REAL, PATH_INIT_STAGE1, 0750) != 0) {
        goto fallback_umount;
    }

    /* 2. 执行已将第二阶段入口重定向到 /data/ksudual_s2 的原版 first_stage_init */
    execve(PATH_INIT_STAGE1, argv, envp);

fallback_umount:
    unlink(PATH_INIT_STAGE1);
    unlink(PATH_STAGE2_KO);
    unlink(PATH_STAGE2_CFG);
    unlink(PATH_STAGE2_BIN);
    (void)umount2(PATH_STAGE_DIR, MNT_DETACH);

fallback:
    /* 回退：直接运行未修改的原版 /init.real，尽量保证系统可启动 */
    execve(PATH_INIT_REAL, argv, envp);
    return 127;
}

static int stage2_main(int argc, char **argv, char **envp) {
    klog_open();

    enum bank_flag_result flag_rc = consume_bank_once_flag(PATH_BANK_ONCE_FLAG, PATH_METADATA_DIR);
    if (flag_rc == BANK_FLAG_CONSUMED) {
        klog("bank mode: one-shot flag consumed, skipping kernelsu.ko");
    } else {
        int preserve_err = 0;
        if (flag_rc == BANK_FLAG_ERROR) {
            record_last_error("stage2: bank_once flag error, falling back to work mode");
            preserve_err = 1;
        }
        load_kernelsu_module(preserve_err);
    }

    cleanup_stage_tmpfs();

    /* 规范构造 /system/bin/init selinux_setup 参数表（兼容任意 argc） */
    int out_argc = (argc >= 2) ? argc : 2;
    char **new_argv = calloc((size_t)out_argc + 1, sizeof(char *));
    if (!new_argv) {
        char *fallback_argv[] = { (char *)PATH_SYSTEM_INIT, (char *)"selinux_setup", NULL };
        klog_close();
        execve(PATH_SYSTEM_INIT, fallback_argv, envp);
        klog_open();
        klog("execve(%s) fallback failed: errno=%d", PATH_SYSTEM_INIT, errno);
        klog_close();
        return 127;
    }
    new_argv[0] = (char *)PATH_SYSTEM_INIT;
    if (argc >= 2) {
        for (int i = 1; i < argc; i++) {
            new_argv[i] = argv[i];
        }
    } else {
        new_argv[1] = (char *)"selinux_setup";
    }
    new_argv[out_argc] = NULL;

    klog_close();
    execve(PATH_SYSTEM_INIT, new_argv, envp);
    int exec_err = errno;
    klog_open();
    klog("execve(%s) failed: errno=%d", PATH_SYSTEM_INIT, exec_err);
    klog_close();
    free(new_argv);
    return 127;
}

/*
 * 非 PID 1 自检入口（用于宿主机/设备侧单元测试，绝不触发任何内核加载或挂载）。
 */
static int selftest_main(int argc, char **argv) {
    if (argc == 5 && strcmp(argv[1], "--test-patch-modinfo") == 0) {
        size_t len = 0;
        uint8_t *orig = read_file_all(argv[2], &len);
        if (!orig) {
            fprintf(stderr, "read failed: %s\n", argv[2]);
            return 2;
        }
        size_t out_len = 0;
        uint8_t *patched = patch_ko_vermagic(orig, len, argv[4], &out_len);
        free(orig);
        if (!patched) {
            fprintf(stderr, "patch_ko_vermagic failed\n");
            return 3;
        }
        int fd = open(argv[3], O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd < 0 || write_all(fd, patched, out_len) != 0) {
            if (fd >= 0) close(fd);
            free(patched);
            fprintf(stderr, "write failed: %s\n", argv[3]);
            return 4;
        }
        close(fd);
        free(patched);
        printf("PATCH_MODINFO_OK len=%zu\n", out_len);
        return 0;
    }
    if (argc == 5 && strcmp(argv[1], "--test-patch-kallsyms") == 0) {
        size_t len = 0;
        uint8_t *buf = read_file_all(argv[2], &len);
        if (!buf) {
            fprintf(stderr, "read failed: %s\n", argv[2]);
            return 2;
        }
        struct ksym_patch_stats st;
        if (patch_ko_kallsyms(buf, len, argv[4], 0, &st) != 0) {
            free(buf);
            fprintf(stderr, "patch_ko_kallsyms failed\n");
            return 3;
        }
        int fd = open(argv[3], O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd < 0 || write_all(fd, buf, len) != 0) {
            if (fd >= 0) close(fd);
            free(buf);
            fprintf(stderr, "write failed: %s\n", argv[3]);
            return 4;
        }
        close(fd);
        free(buf);
        printf("PATCH_KALLSYMS_OK total=%zu resolved=%zu unresolved=%zu already=%d\n",
               st.total_undef, st.resolved, st.unresolved, st.already_loaded);
        return 0;
    }
    if (argc == 4 && strcmp(argv[1], "--test-consume-flag") == 0) {
        enum bank_flag_result rc = consume_bank_once_flag(argv[2], argv[3]);
        printf("CONSUME_RC=%d\n", (int)rc);
        return 0;
    }
    if (argc == 4 && strcmp(argv[1], "--test-patch-init") == 0) {
        if (patch_init_real_to(argv[2], argv[3], 0750) != 0) {
            fprintf(stderr, "patch_init_real_to failed: errno=%d\n", errno);
            return 5;
        }
        printf("PATCH_INIT_OK\n");
        return 0;
    }
    if (argc == 3 && strcmp(argv[1], "--test-parse-cfg") == 0) {
        char out[512];
        parse_ksu_config(argv[2], out, sizeof(out));
        printf("%s\n", out);
        return 0;
    }
    if (argc == 3 && strcmp(argv[1], "--test-read-proc") == 0) {
        char buf[64];
        ssize_t n = read_small_proc_text(argv[2], buf, sizeof(buf));
        if (n <= 0) {
            fprintf(stderr, "read_small_proc_text failed: n=%zd errno=%d\n", n, errno);
            return 6;
        }
        printf("READ_PROC_OK bytes=%zd val=%s", n, buf);
        if (buf[n - 1] != '\n') printf("\n");
        return 0;
    }
    fprintf(stderr, "usage (non-PID1): --test-patch-modinfo | --test-patch-kallsyms | "
                    "--test-consume-flag | --test-patch-init | --test-parse-cfg | --test-read-proc\n");
    return 1;
}

int main(int argc, char **argv, char **envp) {
    if (getpid() != 1 && argc >= 2 && strncmp(argv[1], "--test-", 7) == 0) {
        return selftest_main(argc, argv);
    }
    if ((argc >= 2 && strcmp(argv[1], "selinux_setup") == 0) ||
        (argc >= 1 && argv[0] != NULL && strcmp(argv[0], PATH_STAGE2_BIN) == 0)) {
        return stage2_main(argc, argv, envp);
    }
    return stage1_main(argc, argv, envp);
}
