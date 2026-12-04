package fc.PrintingApplication.TP2;

import static org.lwjgl.glfw.GLFW.GLFW_FALSE;
import static org.lwjgl.glfw.GLFW.GLFW_VISIBLE;
import static org.lwjgl.glfw.GLFW.glfwCreateWindow;
import static org.lwjgl.glfw.GLFW.glfwDefaultWindowHints;
import static org.lwjgl.glfw.GLFW.glfwInit;
import static org.lwjgl.glfw.GLFW.glfwMakeContextCurrent;
import static org.lwjgl.glfw.GLFW.glfwWindowHint;
import static org.lwjgl.opengl.GL11.glViewport;
import static org.lwjgl.opengl.GL20.glBindAttribLocation;
import static org.lwjgl.system.MemoryUtil.NULL;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import javax.imageio.ImageIO;
import javax.swing.text.Segment;

import org.lwjgl.BufferUtils;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import com.owens.oobjloader.builder.Build;
import com.owens.oobjloader.builder.Face;
import com.owens.oobjloader.builder.FaceVertex;
import com.owens.oobjloader.parser.Parse;

import fc.GLObjects.GLProgram;
import fc.GLObjects.GLRenderTarget;
import fc.GLObjects.GLShaderMatrixParameter;
import fc.Math.AABB;
import fc.Math.Matrix;
import fc.Math.Vec2i;
import fc.Math.Vec3f;

public class Main
{

	static final float LAYER_HEIGHT = 0.20f;  // pas vertical (mm)
	static final float PIXEL_SIZE   = 0.05f;  // 1 pixel = 0,05 mm
	static final float MARGIN_XY    = 10f;    // 1 cm de chaque côté en X et Y (mm)

	static final boolean GPU = true;          // true : remplissage GPU, false : scanline CPU (TP1)

	static final int     RED_MIN        = 64;    // rouge le plus sombre (matière à >= FADE_DISTANCE du bord)
	static final int     RED_MAX        = 255;   // rouge vif (matière au bord)
	static final float   FADE_DISTANCE  = 0.6f;  // distance au bord (mm) à partir de laquelle le rouge vaut RED_MIN
	static final float   DP_NONE        = 1e30f; // "pas de fragment" dans une couche
	static final float   DP_EPS         = 1e-4f; // tolérance (mm) sur la comparaison

	// Le readback OpenGL commence par la ligne du bas (origine GL en bas à gauche).
	// Si les PNG GPU sortent à l'envers, passer à false.
	static final boolean FLIP_READBACK = true;

	// Ressources OpenGL (initialisées une fois la taille des bitmaps connue)

	GLRenderTarget rt;
	GLProgram shader;
	GLShaderMatrixParameter matParam;


	public static void checkGLErrorState()
	{
		int err = GL11.glGetError();
		if (err != 0)
			throw new IllegalStateException("OpenGL is in error state " + err);
	}

	static void checkStencil()
	{
		int type = GL30.glGetFramebufferAttachmentParameteri(GL30.GL_FRAMEBUFFER,
				GL30.GL_STENCIL_ATTACHMENT, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
		int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
		System.out.println("stencil attaché : " + (type != GL11.GL_NONE)
				+ " | FBO complet : " + (status == GL30.GL_FRAMEBUFFER_COMPLETE));
	}

	// ------------------------------------------------------------------
	// main : contexte OpenGL invisible (pas de rendu écran)
	// ------------------------------------------------------------------

	public static void main(String[] args)
	{
		glfwInit();
		glfwDefaultWindowHints();
		glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
		long window = glfwCreateWindow(100, 100, "Dummy", NULL, NULL);

		glfwMakeContextCurrent(window);
		GL.createCapabilities();

		new Main().parseObjFile("3d_models/CuteOcto.obj");

		GLFW.glfwDestroyWindow(window);
		GLFW.glfwTerminate();
	}

	void initGL(int width, int height)
	{
		rt = new GLRenderTarget(width, height, GL30.GL_RGBA32I, GL30.GL_RGBA_INTEGER, GL11.GL_INT);

		shader = new GLProgram()
		{
			@Override
			protected void preLinkStep()
			{
				glBindAttribLocation(m_ProgramId, 0, "in_Position");
			}
		};
		shader.init(new MyVShader(), new MyFShader());

		matParam = new GLShaderMatrixParameter("u_mvpMatrix");
		matParam.init(shader);
		rt.bind();
		int rb = GL30.glGenRenderbuffers();
		GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, rb);
		GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH24_STENCIL8, width, height);
		GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT,
				GL30.GL_RENDERBUFFER, rb);
		rt.unbind();
	}

	public void parseObjFile(String filename)
	{
		AABB aa = new AABB();
		List<float[]> triangles = new ArrayList<float[]>();
		List<float[]> peelTriangles = new ArrayList<float[]>(); // depth peeling : toutes les faces

		try
		{
			Build builder = new Build();
			Parse obj = new Parse(builder, new File(filename).toURI().toURL());

			for (FaceVertex vertex : builder.faceVerticeList)
				aa.enlarge(new Vec3f(vertex.v.x, vertex.v.y, vertex.v.z));

			aa.addMargin(new Vec3f(MARGIN_XY, MARGIN_XY, 0));

			Vec3f boxMin = aa.getMin();
			Vec3f boxMax = aa.getMax();

			for (Face face : builder.faces)
			{
				for (int i = 1; i <= (face.vertices.size() - 2); i++)
				{
					FaceVertex vertex1 = builder.faceVerticeList.get(face.vertices.get(0).index);
					FaceVertex vertex2 = builder.faceVerticeList.get(face.vertices.get(i).index);
					FaceVertex vertex3 = builder.faceVerticeList.get(face.vertices.get(i + 1).index);

					// Depth peeling : les faces horizontales sont de vraies couches, on les garde
					triangles.add(new float[] {
						vertex1.v.x, vertex1.v.y, vertex1.v.z,
						vertex2.v.x, vertex2.v.y, vertex2.v.z,
						vertex3.v.x, vertex3.v.y, vertex3.v.z });
				}
			}

			int width  = (int) Math.ceil((boxMax.x - boxMin.x) / PIXEL_SIZE);
			int height = (int) Math.ceil((boxMax.y - boxMin.y) / PIXEL_SIZE);
			int nbSlices = (int) Math.floor((boxMax.z - boxMin.z) / LAYER_HEIGHT + 1e-4f) + 1;

			File outDir = new File("tranchesDepthPeeling");
			outDir.mkdirs();

			initGL(width, height);

			sliceDepthPeeling(triangles, boxMin, boxMax, width, height, nbSlices, outDir);

			rt.dispose();

			System.out.println(nbSlices + " tranches écrites dans " + outDir.getAbsolutePath()
					+ " (bitmaps " + width + "x" + height + ")");
		}
		catch (java.io.FileNotFoundException e)
		{
			System.out.println("FileNotFoundException loading file " + filename + ", e=" + e);
			e.printStackTrace();
		}
		catch (java.io.IOException e)
		{
			System.out.println("IOException loading file " + filename + ", e=" + e);
			e.printStackTrace();
		}
	}

	static void writePng(float[][][] pixels, File file)
	{
		int h = pixels.length;
		int w = pixels[0].length;
		BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);

		for (int y = 0; y < h; y++)
		{
			int row = FLIP_READBACK ? (h - 1 - y) : y;
			for (int x = 0; x < w; x++)
			{
				float[] p = pixels[y][x];
				boolean inside = p[0] != 0 || p[1] != 0 || p[2] != 0;
				img.setRGB(x, row, inside ? 0xFFFFFF : 0x000000);
			}
		}

		try { ImageIO.write(img, "png", file); }
		catch (Exception e) { e.printStackTrace(); }
	}

	static final String DP_VS =
		"#version 330 core\n" +
		"layout(location = 0) in vec3 in_Position;\n" +
		"uniform vec2  u_origin;\n" +
		"uniform vec2  u_extent;\n" +
		"uniform float u_zLo;\n" +
		"uniform float u_zRange;\n" +
		"out float v_z;\n" +
		"void main() {\n" +
		"  v_z = in_Position.z;\n" +
		"  vec2 ndc = (in_Position.xy - u_origin) / u_extent * 2.0 - 1.0;\n" +
		"  gl_Position = vec4(ndc, (in_Position.z - u_zLo) / u_zRange * 2.0 - 1.0, 1.0);\n" +
		"}\n";

	static final String DP_FS_COUNT =
		"#version 330 core\n" +
		"out vec4 o_color;\n" +
		"void main() { o_color = vec4(0.0); }\n";

	static final String DP_FS_PEEL =
		"#version 330 core\n" +
		"in float v_z;\n" +
		"uniform sampler2D u_prev;\n" +
		"out vec4 o_color;\n" +
		"void main() {\n" +
		"  float prev = texelFetch(u_prev, ivec2(gl_FragCoord.xy), 0).r;\n" +
		"  if (v_z <= prev) discard;\n" +
		"  o_color = vec4(v_z, 0.0, 0.0, 0.0);\n" +
		"}\n";

	static int dpLink(String vs, String fs)
	{
		int v = GL20.glCreateShader(GL20.GL_VERTEX_SHADER);
		GL20.glShaderSource(v, vs);
		GL20.glCompileShader(v);
		if (GL20.glGetShaderi(v, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE)
			throw new IllegalStateException("Vertex shader :\n" + GL20.glGetShaderInfoLog(v));

		int f = GL20.glCreateShader(GL20.GL_FRAGMENT_SHADER);
		GL20.glShaderSource(f, fs);
		GL20.glCompileShader(f);
		if (GL20.glGetShaderi(f, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE)
			throw new IllegalStateException("Fragment shader :\n" + GL20.glGetShaderInfoLog(f));

		int p = GL20.glCreateProgram();
		GL20.glAttachShader(p, v);
		GL20.glAttachShader(p, f);
		GL20.glLinkProgram(p);
		if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE)
			throw new IllegalStateException("Link :\n" + GL20.glGetProgramInfoLog(p));
		return p;
	}

	static int redFromDistance(float dist)
	{
		float t = Math.min(Math.max(dist / FADE_DISTANCE, 0f), 1f);
		return Math.round(RED_MAX - (RED_MAX - RED_MIN) * t);
	}


	void sliceDepthPeeling(List<float[]> tris, Vec3f boxMin, Vec3f boxMax,
			int width, int height, int nbSlices, File outDir) throws java.io.IOException
	{
		int nPix = width * height;

		// --- Géométrie  ---
		FloatBuffer data = BufferUtils.createFloatBuffer(tris.size() * 9);
		for (float[] t : tris)
			data.put(t);
		data.flip();
		int nbVertices = tris.size() * 3;

		int vao = GL30.glGenVertexArrays();
		GL30.glBindVertexArray(vao);
		int vbo = GL15.glGenBuffers();
		GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
		GL15.glBufferData(GL15.GL_ARRAY_BUFFER, data, GL15.GL_STATIC_DRAW);
		GL20.glEnableVertexAttribArray(0);
		GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 0, 0L);

		// --- Programmes + projection orthographique sur la boîte englobante ---
		int progCount = dpLink(DP_VS, DP_FS_COUNT);
		int progPeel  = dpLink(DP_VS, DP_FS_PEEL);
		float zLo    = boxMin.z - 1f;                  // 1 mm de garde pour éviter tout clipping en Z
		float zRange = (boxMax.z - boxMin.z) + 2f;
		for (int prog : new int[] { progCount, progPeel })
		{
			GL20.glUseProgram(prog);
			GL20.glUniform2f(GL20.glGetUniformLocation(prog, "u_origin"), boxMin.x, boxMin.y);
			GL20.glUniform2f(GL20.glGetUniformLocation(prog, "u_extent"), width * PIXEL_SIZE, height * PIXEL_SIZE);
			GL20.glUniform1f(GL20.glGetUniformLocation(prog, "u_zLo"), zLo);
			GL20.glUniform1f(GL20.glGetUniformLocation(prog, "u_zRange"), zRange);
		}
		GL20.glUseProgram(progPeel);
		GL20.glUniform1i(GL20.glGetUniformLocation(progPeel, "u_prev"), 0);

		// --- Render targets : 2 textures R32F (ping-pong) + depth/stencil partagé ---
		int[] fbo = new int[2];
		int[] tex = new int[2];
		int depthStencil = GL30.glGenRenderbuffers();
		GL30.glBindRenderbuffer(GL30.GL_RENDERBUFFER, depthStencil);
		GL30.glRenderbufferStorage(GL30.GL_RENDERBUFFER, GL30.GL_DEPTH24_STENCIL8, width, height);

		for (int i = 0; i < 2; i++)
		{
			tex[i] = GL11.glGenTextures();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex[i]);
			GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, width, height, 0, GL11.GL_RED, GL11.GL_FLOAT, 0L);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);

			fbo[i] = GL30.glGenFramebuffers();
			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo[i]);
			GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tex[i], 0);
			GL30.glFramebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_STENCIL_ATTACHMENT,
					GL30.GL_RENDERBUFFER, depthStencil);
			if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE)
				throw new IllegalStateException("Framebuffer " + i + " incomplet");
		}

		GL11.glViewport(0, 0, width, height);
		GL11.glDisable(GL11.GL_CULL_FACE);
		GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);

		// --- Comptage des couches au stencil ---
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo[0]);
		GL20.glUseProgram(progCount);
		GL11.glColorMask(true, true, true, true);
		GL11.glDepthMask(true);
		GL11.glStencilMask(0xFF);
		GL11.glClearStencil(0);
		GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT | GL11.GL_STENCIL_BUFFER_BIT);

		GL11.glDisable(GL11.GL_DEPTH_TEST);
		GL11.glColorMask(false, false, false, false);
		GL11.glEnable(GL11.GL_STENCIL_TEST);
		GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 0xFF);
		GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL14.GL_INCR_WRAP);
		GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, nbVertices);
		GL11.glDisable(GL11.GL_STENCIL_TEST);
		GL11.glColorMask(true, true, true, true);

		ByteBuffer stencil = BufferUtils.createByteBuffer(nPix);
		GL11.glReadPixels(0, 0, width, height, GL11.GL_STENCIL_INDEX, GL11.GL_UNSIGNED_BYTE, stencil);
		int maxLayers = 0;
		for (int i = 0; i < nPix; i++)
			maxLayers = Math.max(maxLayers, stencil.get(i) & 0xFF);
		System.out.println("Depth peeling : " + maxLayers + " couches au maximum par pixel (stencil)");

		// --- Epluchage ---
		List<float[]> layers = new ArrayList<float[]>();
		FloatBuffer buf = BufferUtils.createFloatBuffer(nPix);

		GL20.glUseProgram(progPeel);
		GL11.glEnable(GL11.GL_DEPTH_TEST);
		GL11.glDepthFunc(GL11.GL_LESS);

		// "couche -1" à -infini : la couche 0 accepte tous les fragments
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo[1]);
		GL30.glClearBufferfv(GL30.GL_COLOR, 0, new float[] { -DP_NONE, -DP_NONE, -DP_NONE, -DP_NONE });

		for (int i = 0; i < maxLayers; i++)
		{
			int cur = i % 2, prev = 1 - cur;

			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo[cur]);
			GL30.glClearBufferfv(GL30.GL_COLOR, 0, new float[] { DP_NONE, DP_NONE, DP_NONE, DP_NONE });
			GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);

			GL13.glActiveTexture(GL13.GL_TEXTURE0);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex[prev]);
			GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, nbVertices);

			float[] layer = new float[nPix];
			buf.clear();
			GL11.glReadPixels(0, 0, width, height, GL11.GL_RED, GL11.GL_FLOAT, buf);
			buf.get(layer);

			boolean empty = true;
			for (int p = 0; p < nPix && empty; p++)
				empty = layer[p] >= DP_NONE;
			if (empty)
				break;
			layers.add(layer);
		}

		// --- Libération GL ---
		GL11.glDisable(GL11.GL_DEPTH_TEST);
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
		GL30.glDeleteFramebuffers(fbo);
		GL11.glDeleteTextures(tex);
		GL30.glDeleteRenderbuffers(depthStencil);
		GL20.glDeleteProgram(progCount);
		GL20.glDeleteProgram(progPeel);
		GL15.glDeleteBuffers(vbo);
		GL30.glDeleteVertexArrays(vao);

		if (layers.isEmpty())
			throw new IllegalStateException("Aucun fragment rasterisé : vérifier le modèle et la boîte englobante");

		// --- Pixels contenant de la matière (couche 0 présente) ---
		float[] first = layers.get(0);
		int nActive = 0;
		for (int i = 0; i < nPix; i++)
			if (first[i] < DP_NONE)
				nActive++;

		int[] active = new int[nActive];   // indice dans la lecture GL (ligne 0 = bas)
		int[] outIdx = new int[nActive];   // indice dans le PNG (ligne 0 = haut)
		for (int i = 0, n = 0; i < nPix; i++)
		{
			if (first[i] < DP_NONE)
			{
				active[n] = i;
				outIdx[n] = (height - 1 - i / width) * width + (i % width);
				n++;
			}
		}

		// --- Une bitmap par tranche ---
		int nLayers = layers.size();
		int[] rgb = new int[nPix];
		BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);

		for (int k = 0; k < nbSlices; k++)
		{
			float zCut = boxMin.z + k * LAYER_HEIGHT;
			Arrays.fill(rgb, 0); // noir = pas de matière

			for (int a = 0; a < nActive; a++)
			{
				int idx = active[a];
				for (int j = 0; 2 * j + 1 < nLayers; j++)
				{
					float z0 = layers.get(2 * j)[idx];
					if (z0 > zCut + DP_EPS)
						break;                     // couches triées : aucune paire suivante ne contient zCut
					float z1 = layers.get(2 * j + 1)[idx];
					if (z1 >= DP_NONE)
						break;                     // couche impaire (maillage non étanche) : ignorée
					if (zCut <= z1 + DP_EPS)
					{
						float dist = Math.min(zCut - z0, z1 - zCut); // distance au bord Z le plus proche
						rgb[outIdx[a]] = redFromDistance(dist) << 16;
						break;
					}
				}
			}

			img.setRGB(0, 0, width, height, rgb, 0, width);
			ImageIO.write(img, "png", new File(outDir, String.format("tranche%03d.png", k)));
		}
	}
}