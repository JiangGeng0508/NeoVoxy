package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.testing.GpuTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.Arrays;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opengl.GL45C.*;

@EnabledIfSystemProperty(named = "voxy.verifyTerrainGpu", matches = "true")
class NodeCleanerGpuTest {
    @Test void productionSortHandlesFlaggedSeedsPartialGroupsAndInvalidNodes() {
        try (var context = GpuTestContext.open("NodeCleanerGpuTest")) {
            for (boolean checked : new boolean[]{false, true}) {
                var shader = compile(source(checked));
                try {
                    for (int count : new int[]{1, 17, 513, 2053}) verifySort(shader, count);
                } finally { shader.free(); }
            }
        }
    }

    @Test void duplicateInsertionStopsBeforeDereferencingTerminationSentinel() {
        try (var context = GpuTestContext.open("NodeCleanerGpuTest")) {
            String source = source(true).replace("void main()", "void productionMain()");
            source += """
                    void main() {
                        if (gl_LocalInvocationID.x != 0u) return;
                        for (uint i=0u; i<OUTPUT_SIZE; i++) initalSort[i]=0x80000000u;
                        initalSort[0]=1u;
                        bubbleSortInital(visibility[1], 1u);
                        // A displaced seed retains its flag bit when passed to the next slot.
                        atomicDerefMaxExchangeLocal(1u, 0x80000002u);
                        atomicDerefMaxExchangeGlobal(0u, 0x80000002u);
                    }
                    """;
            var shader = compile(source);
            int visibility = buffer(new int[]{100, 1, 200});
            int output = buffer(new int[256]);
            int errors = buffer(new int[1]);
            try {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, visibility);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, output);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, errors);
                shader.bind();
                glDispatchCompute(1, 1, 1);
                glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
                int[] result = new int[1];
                glGetNamedBufferSubData(errors, 0, result);
                assertEquals(0, result[0], "no flagged or termination index may reach visibility storage");
                assertEquals(GL_NO_ERROR, glGetError());
            } finally {
                shader.free();
                glDeleteBuffers(new int[]{visibility, output, errors});
            }
        }
    }

    private static void verifySort(Shader shader, int count) {
        int[] visibility = new int[count], nodes = new int[count * 4];
        Arrays.fill(visibility, -1);
        Arrays.fill(nodes, -1);
        var expected = new HashSet<Integer>();
        // Keep fewer than OUTPUT_SIZE valid candidates; every one must survive the fuzzy sort.
        for (int i = 1; i < count; i++) {
            if (i % 11 != 0) continue;
            visibility[i] = count - i;
            int kind = i % 6;
            nodes[i * 4] = kind == 4 ? 4 << 28 : 0;
            nodes[i * 4 + 1] = 0;
            nodes[i * 4 + 2] = switch (kind) {
                case 1 -> 0xFFFFFF; // absent mesh
                case 2 -> 0xFFFFFE; // empty mesh
                case 3 -> 1 << 24; // outstanding request
                default -> 0;
            };
            nodes[i * 4 + 3] = 0xFFFFFF;
            if (kind == 5) Arrays.fill(nodes, i * 4, i * 4 + 4, -1);
            if (kind == 0) expected.add(i);
        }
        int vb = buffer(visibility), nb = buffer(nodes), ob = buffer(new int[256]), errors = buffer(new int[1]);
        try {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, vb);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, ob);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, nb);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, errors);
            shader.bind();
            glDispatchCompute((count + 511) / 512, 1, 1);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            int[] ids = new int[256], violations = new int[1];
            glGetNamedBufferSubData(ob, 0, ids);
            glGetNamedBufferSubData(errors, 0, violations);
            var actual = new HashSet<Integer>();
            for (int id : ids) {
                assertTrue(id >= 0 && id < count, "output ID " + id + " / " + count);
                if (id != 0) assertTrue(actual.add(id), "duplicate candidate " + id);
            }
            assertEquals(expected, actual, "eligible geometry at visibility length " + count);
            assertEquals(0, violations[0], "out-of-range visibility access");
            assertEquals(GL_NO_ERROR, glGetError());
        } finally { glDeleteBuffers(new int[]{vb, nb, ob, errors}); }
    }

    private static String source(boolean checked) {
        String source = ShaderLoader.parse("voxy:lod/hierarchical/cleaner/sort_visibility.comp")
                .replaceAll("printf\\([^\\n]*\\);", "");
        if (!checked) return source;
        // Audit actual executed reads without relying on undefined out-of-range driver behaviour.
        var result = new StringBuilder();
        int from = 0, at;
        while ((at = source.indexOf("visibility[", from)) >= 0) {
            result.append(source, from, at).append("checkedVisibility(");
            int start = at + "visibility[".length(), end = start, depth = 1;
            while (depth != 0) {
                char c = source.charAt(end++);
                if (c == '[') depth++;
                if (c == ']') depth--;
            }
            result.append(source, start, end - 1).append(')');
            from = end;
        }
        result.append(source, from, source.length());
        String instrumented = result.toString();
        int insert = instrumented.indexOf("//Returns the id");
        return instrumented.substring(0, insert) + """
                layout(binding=4,std430) buffer AccessAudit { uint invalidReads; };
                uint checkedVisibility(uint id) {
                    if (id >= uint(visibility.length())) { atomicAdd(invalidReads, 1u); return uint(-1); }
                    return visibility[id];
                }
                """ + instrumented.substring(insert);
    }

    private static Shader compile(String source) {
        return Shader.make().define("WORK_SIZE", 64).define("ELEMS_PER_THREAD", 8)
                .define("OUTPUT_SIZE", 256).define("VISIBILITY_BUFFER_BINDING", 1)
                .define("OUTPUT_BUFFER_BINDING", 2).define("NODE_DATA_BINDING", 3)
                .addSource(ShaderType.COMPUTE, source).compile();
    }

    private static int buffer(int[] data) {
        int buffer = glCreateBuffers();
        glNamedBufferData(buffer, data, GL_DYNAMIC_DRAW);
        return buffer;
    }
}
