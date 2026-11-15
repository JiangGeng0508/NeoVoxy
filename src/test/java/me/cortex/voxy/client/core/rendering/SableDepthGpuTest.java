package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.testing.GpuTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opengl.GL45C.*;

@EnabledIfSystemProperty(named = "voxy.verifyScreenspaceGpu", matches = "true")
class SableDepthGpuTest {
    @Test void copyPreservesSingleDepthUnitChangesAndDiscardsEqualOrFartherDepth() {
        verify(false);
    }

    @Test void restoreKeepsNewShipDepthAndRestoresUnchangedTerrainAndSky() {
        verify(true);
    }

    private static void verify(boolean restore) {
        try (var context = GpuTestContext.open("SableDepthGpuTest")) {
            var shader = Shader.make().addSource(ShaderType.VERTEX, """
                    #version 460 core
                    out vec2 UV;
                    void main() {
                        UV=vec2((gl_VertexID<<1)&2, gl_VertexID&2);
                        gl_Position=vec4(UV*2.0-1.0, 0.0, 1.0);
                    }
                    """).add(ShaderType.FRAGMENT, restore ? "voxy:post/depth_restore_unchanged.frag"
                    : "voxy:post/depth_copy_changed.frag").compile();
            int vao = glCreateVertexArrays(), fb = glCreateFramebuffers();
            try {
                glBindVertexArray(vao);
                glBindFramebuffer(GL_FRAMEBUFFER, fb);
                glNamedFramebufferDrawBuffer(fb, GL_NONE);
                glNamedFramebufferReadBuffer(fb, GL_NONE);
                glEnable(GL_DEPTH_TEST);
                glDepthFunc(GL_ALWAYS);
                glDepthMask(true);
                for (int format : new int[]{GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT32F}) {
                    float unit = 1f / 16777215f;
                    float[] merged = {.25f, .25f, .25f, .25f, 1f, 1f, .125f, .99f};
                    float[] after = {.25f, .25f-unit, .25f-2*unit, .25f+unit, 1f, 1f-unit, .1f, .98f};
                    float[] before = restore ? new float[]{.75f, .75f, .75f, .75f, 1f, 1f, .2f, 1f} : merged;
                    int bt = texture(format, before), mt = texture(format, merged), at = texture(format, after);
                    int output = texture(GL_DEPTH_COMPONENT32F, new float[before.length]);
                    try {
                        if (format == GL_DEPTH_COMPONENT24) {
                            int[] mergedBits = new int[merged.length], afterBits = new int[after.length];
                            glGetTextureImage(mt, 0, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, mergedBits);
                            glGetTextureImage(at, 0, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, afterBits);
                            assertEquals(1, (mergedBits[1] >>> 8) - (afterBits[1] >>> 8), "one D24 unit");
                            assertEquals(2, (mergedBits[2] >>> 8) - (afterBits[2] >>> 8), "two D24 units");
                        }
                        // D24 -> float CPU readback and shader sampling can round differently.
                        // Probe each input independently, without either production comparison.
                        before = sampledDepth(bt, before.length);
                        merged = sampledDepth(mt, merged.length);
                        after = sampledDepth(at, after.length);
                        assertTrue(after[1] < merged[1], "one-unit fixture must remain distinguishable");
                        assertTrue(after[2] < after[1], "two-unit fixture must remain distinguishable");
                        assertEquals(merged[0], after[0], "equal fixture");
                        assertTrue(after[3] > merged[3], "farther fixture");
                        assertEquals(merged[4], after[4], "unchanged sky fixture");
                        for (int i : new int[]{5, 6, 7}) assertTrue(after[i] < merged[i], "nearer fixture " + i);
                        glBindTextureUnit(0, bt);
                        glBindTextureUnit(1, restore ? mt : at);
                        glBindTextureUnit(2, at);
                        glNamedFramebufferTexture(fb, GL_DEPTH_ATTACHMENT, output, 0);
                        assertEquals(GL_FRAMEBUFFER_COMPLETE, glCheckNamedFramebufferStatus(fb, GL_FRAMEBUFFER));
                        glClearNamedFramebufferfv(fb, GL_DEPTH, 0, new float[]{.875f});
                        glViewport(0, 0, before.length, 1);
                        shader.bind();
                        glDrawArrays(GL_TRIANGLES, 0, 3);
                        float[] result = new float[before.length];
                        glGetTextureImage(output, 0, GL_DEPTH_COMPONENT, GL_FLOAT, result);
                        for (int i = 0; i < result.length; i++) {
                            boolean nearer = i == 1 || i == 2 || i == 5 || i == 6 || i == 7;
                            float expected = nearer ? after[i] : restore ? before[i] : .875f;
                            assertEquals(expected, result[i], "format " + format + " pixel " + i);
                        }
                        assertEquals(GL_NO_ERROR, glGetError());
                    } finally { glDeleteTextures(new int[]{bt, mt, at, output}); }
                }
            } finally {
                shader.free();
                glBindFramebuffer(GL_FRAMEBUFFER, 0);
                glDeleteFramebuffers(fb);
                glDeleteVertexArrays(vao);
            }
        }
    }

    private static float[] sampledDepth(int texture, int width) {
        var probe = Shader.make().addSource(ShaderType.COMPUTE, """
                #version 460 core
                layout(local_size_x = 1) in;
                layout(binding = 0) uniform sampler2D depthTex;
                layout(std430, binding = 0) writeonly buffer Samples { float values[]; };
                void main() {
                    uint x = gl_GlobalInvocationID.x;
                    values[x] = texelFetch(depthTex, ivec2(x, 0), 0).r;
                }
                """).compile();
        int buffer = glCreateBuffers();
        try {
            glNamedBufferStorage(buffer, (long) width * Float.BYTES, 0);
            glBindTextureUnit(0, texture);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, buffer);
            probe.bind();
            glDispatchCompute(width, 1, 1);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            float[] samples = new float[width];
            glGetNamedBufferSubData(buffer, 0, samples);
            return samples;
        } finally {
            glDeleteBuffers(buffer);
            probe.free();
        }
    }

    private static int texture(int format, float[] values) {
        int texture = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(texture, 1, format, values.length, 1);
        glTextureParameteri(texture, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTextureParameteri(texture, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTextureSubImage2D(texture, 0, 0, 0, values.length, 1, GL_DEPTH_COMPONENT, GL_FLOAT, values);
        return texture;
    }
}
