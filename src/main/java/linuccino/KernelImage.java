package linuccino;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** The custom sections of unkernel.wasm: they carry the initramfs and the command line. */
final class KernelImage {
    private final byte[] b;
    private int pos = 8;
    private final Map<String, byte[]> sections = new HashMap<>();

    KernelImage(byte[] wasm) {
        b = wasm;
        while (pos < b.length) {
            int id = b[pos++], size = leb(), end = pos + size;
            if (id == 0) {
                int n = leb();
                String name = new String(b, pos, n, StandardCharsets.UTF_8);
                if (name.startsWith("unkernel.")) sections.put(name, java.util.Arrays.copyOfRange(b, pos + n, end));
            }
            pos = end;
        }
    }

    byte[] initrd() { return sections.get("unkernel.initrd"); }
    String cmdline() { return new String(sections.get("unkernel.cmdline"), StandardCharsets.UTF_8); }

    private int leb() {
        int r = 0;
        for (int s = 0; ; s += 7) {
            byte x = b[pos++];
            r |= (x & 127) << s;
            if (x >= 0) return r;
        }
    }
}
