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
import java.lang.reflect.Array;
import java.nio.Buffer;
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

	int[][][] tabPixel;

	static class stepPath
	{
		int x;
		int y;
		int nextMovement;
	}

	static class Segment
	{
		int[] p1;
		int[] p2;
		float dx;
		float dy;
		Segment(int x1, int y1, int x2, int y2)
		{
			this.p1 = new int[]{x1,y1};
			this.p2 = new int[]{x2,y2};
			dx = x2-x1;
			dy = y2-y1;
		}
	}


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

		//new Main().parseObjFile("3d_models/CuteOcto.obj");

		GLFW.glfwDestroyWindow(window);
		GLFW.glfwTerminate();
		BufferedImage img;
		try {img = ImageIO.read(new File("tranchesDepthPeeling/tranche017.png"));
			new Main().contouring(img);
		}
		catch (Exception e) { e.printStackTrace(); }
		
	}

	public void parseObjFile(String filename)
	{
		AABB aa = new AABB();
		List<float[]> triangles = new ArrayList<float[]>();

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

			sliceDepthPeeling(triangles, boxMin, boxMax, width, height, nbSlices, outDir);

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
		GLProgram peelProg = new GLProgram()
		{
			@Override
			protected void preLinkStep()
			{
				glBindAttribLocation(m_ProgramId, 0, "in_Position");
			}
		};
		peelProg.init(new MyVShader(), new PeelingFShader());

		GLShaderMatrixParameter peelMat = new GLShaderMatrixParameter("u_mvpMatrix");
		peelMat.init(peelProg);

		// Ortho sur la boîte englobante, 1 mm de garde en Z. Eye-space z = world z, near = -zHi, far = -zLo :
		// profondeur d'un fragment = (zHi - z) / zRange, donc z = zHi - profondeur * zRange
		float zHi = boxMax.z + 1f;
		float zLo = boxMin.z - 1f;
		float zRange = zHi - zLo;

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

		peelProg.begin();
		peelMat.set(Matrix.createOrtho(boxMin.x, boxMin.x + width * PIXEL_SIZE,
				boxMin.y, boxMin.y + height * PIXEL_SIZE, -zHi, -zLo));
		
		GL13.glActiveTexture(GL13.GL_TEXTURE0);
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo[1]);
		GL30.glClearBufferfv(GL30.GL_COLOR, 0, new float[] { -1f, -1f, -1f, -1f });
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex[1]);

		// --- Comptage des couches au stencil ---
		GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo[0]);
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

		GL11.glEnable(GL11.GL_DEPTH_TEST);
		GL11.glDepthFunc(GL11.GL_LESS);

		for (int i = 0; i < maxLayers; i++)
		{
			int cur = i % 2;
			int prev = 1 - cur;

			GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo[cur]);
			GL30.glClearBufferfv(GL30.GL_COLOR, 0, new float[] { DP_NONE, DP_NONE, DP_NONE, DP_NONE });
			GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);

			GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex[prev]);
			GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, nbVertices);

			float[] layer = new float[nPix];
			buf.clear();
			GL11.glReadPixels(0, 0, width, height, GL11.GL_RED, GL11.GL_FLOAT, buf);
			buf.get(layer);

			boolean empty = true;
			for (int p = 0; p < nPix; p++)
			{
				if (layer[p] < DP_NONE)
				{
					layer[p] = zHi - layer[p] * zRange;   // profondeur -> cote Z en mm
					empty = false;
				}
			}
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
					float zTop = layers.get(2 * j)[idx];
					if (zTop < zCut - DP_EPS)
						break;                     // cette paire et les suivantes sont sous zCut
					float zBot = layers.get(2 * j + 1)[idx];
					if (zBot >= DP_NONE)
						break;                     // couche impaire (maillage non étanche) : ignorée
					if (zBot <= zCut + DP_EPS)
					{
						float dist = Math.min(zTop - zCut, zCut - zBot); // distance au bord Z le plus proche
						rgb[outIdx[a]] = redFromDistance(dist) << 16;
						break;
					}
				}
			}

			img.setRGB(0, 0, width, height, rgb, 0, width);
			ImageIO.write(img, "png", new File(outDir, String.format("tranche%03d.png", k)));
		}
	}

	boolean isBlack(int rgb) 
	{
		int seuil = 15;
		int r = (rgb >> 16) & 0xff;
		int g = (rgb >> 8)  & 0xff;
		int b = rgb         & 0xff;
		return r <= seuil && g <= seuil && b <= seuil;
	}

	ArrayList<ArrayList<int[]>> contouring(BufferedImage bitMap){
		ArrayList<ArrayList<stepPath>> contours = new ArrayList<>();
		ArrayList<int[]> contourPixel = new ArrayList<>();
		tabPixel = new int[bitMap.getHeight()][bitMap.getWidth()][2];
		for(int x = 0; x<bitMap.getWidth(); x++)
		{
			for( int y=0; y<bitMap.getHeight(); y++)
			{
				int rgb = bitMap.getRGB(x, y);
				if(isBlack(rgb))
					continue;
				boolean isContour = true;
				if(x>0 && x<bitMap.getWidth() && y>0 && y<bitMap.getHeight())
				{
					isContour = false;
					if(isBlack(bitMap.getRGB(x-1, y)))
						isContour = true;
					if(isBlack(bitMap.getRGB(x+1, y)))
						isContour = true;
					if(isBlack(bitMap.getRGB(x, y-1)))
						isContour = true;
					if(isBlack(bitMap.getRGB(x, y+1)))
						isContour = true;
				}
				if(isContour)
					contourPixel.add(new int[]{x,y,0});
			}
		}
		boolean contourFind = true;
		while(contourFind)
		{
			contourFind = false;
			int xBegin = 0;
			int yBegin = 0;
			for(int i = 0; i<contourPixel.size(); i++)
			{
				int[] current = contourPixel.get(i);
				if(current[2] == 1)
					continue;
				xBegin = current[0];
				yBegin = current[1];
				contourPixel.get(i)[2] = 1;
				contourFind = true;
				break;
			}
			if(contourFind)
			{
				ArrayList<stepPath> path = new ArrayList<>();
				stepPath firstStep = new stepPath();
				firstStep.x = xBegin;
				firstStep.y = yBegin;
				path.add(firstStep);

				boolean buildingContour = true;
				while(buildingContour)
				{
					buildingContour = nextStepPath(path, contourPixel, bitMap);		
				}
				contours.add(path);
			}
		// for(int i = 0; i < path.size(); i++)
		// {
		// 	stepPath current = path.get(i);
		// 	System.out.println("i = " + i + " x = " + current.x + " y = " + current.y + " nextMove = " + current.nextMovement);
		// }
		}
		
		ArrayList<ArrayList<Segment>> segmentsContoursAll = new ArrayList<>();
		for(int i=0; i< contours.size(); i++)
		{	
			ArrayList<Segment> segmentsContour = new ArrayList<>();
			int n = contours.get(i).size();
			smoothing(0, n/2, contours.get(i), segmentsContour);
			smoothing( n/2, n-1, contours.get(i), segmentsContour);
			segmentsContoursAll.add(segmentsContour);
		}
		
		triContours(segmentsContoursAll);


		BufferedImage imgContour = new BufferedImage(bitMap.getWidth(), bitMap.getHeight(), BufferedImage.TYPE_INT_RGB);
		for(int j=0; j<contours.size(); j++)
		{
			ArrayList<stepPath> contour = contours.get(j);
			for(int i=0; i<contour.size(); i++)
			{
				int x = contour.get(i).x;
				int y = contour.get(i).y;
				imgContour.setRGB(x, y, 255 );
			}
		}
		try { ImageIO.write(imgContour, "png", new File("resultContour.png")); }
		catch (Exception e) { e.printStackTrace(); }

		BufferedImage imgSmooth= new BufferedImage(bitMap.getWidth(), bitMap.getHeight(), BufferedImage.TYPE_INT_RGB);
		for(int i=0;  i<segmentsContoursAll.size(); i++)
		{
			for(int j=0; j<segmentsContoursAll.get(i).size(); j++)
			{
				DDATabPixel(segmentsContoursAll.get(i).get(j), imgSmooth, i);
			}
		}
		try { ImageIO.write(imgSmooth, "png", new File("resultSmooth.png")); }
		catch (Exception e) { e.printStackTrace(); }


		orientationContours(segmentsContoursAll);
		ArrayList<ArrayList<int[]>> pointsContourAll = segmentsToPoints(segmentsContoursAll);
		
		return pointsContourAll;
	}

	boolean nextStepPath(ArrayList<stepPath> path, ArrayList <int[]> contourPixel, BufferedImage bitMap)
	{
		stepPath lastStep = path.get(path.size()-1);
		int x = lastStep.x;
		int y = lastStep.y;

		boolean nextStepFound = false;
		stepPath nextStep = new stepPath();

		for(int i=0; i<8; i++){
			if(i==0 && y>0){
				int rgb = bitMap.getRGB(x, y-1);
				if(isBlack(rgb))
					continue;
				else if(x != 0)
				{
					int beforeRGB = bitMap.getRGB(x-1, y-1);
					if(!isBlack(beforeRGB))
						continue;
				}
				y -= 1;
				nextStepFound = true;
			}

			if (i==1 && y>0 && x<bitMap.getWidth()-1)
			{
				int rgb = bitMap.getRGB(x+1, y-1);
				int beforeRGB = bitMap.getRGB(x, y-1);
				if(isBlack(rgb))
					continue;			
				else if(!isBlack(beforeRGB))
					continue;
				x += 1;
				y -= 1;
				nextStepFound = true;
				
			}

			if (i==2 && x<bitMap.getWidth()-1)
			{
				int rgb = bitMap.getRGB(x+1, y);
				if(isBlack(rgb))
					continue;
				else if(y != 0)
				{
					int beforeRGB = bitMap.getRGB(x+1, y-1);
					if(!isBlack(beforeRGB))
						continue;
				}
				x += 1;
				nextStepFound = true;
			}
			if (i==3 && y<bitMap.getHeight()-1 && x<bitMap.getWidth()-1)
			{
				int rgb = bitMap.getRGB(x+1, y+1);
				int beforeRGB = bitMap.getRGB(x+1, y);
				if(isBlack(rgb))
					continue;
				else if(!isBlack(beforeRGB))
					continue;
				x += 1;
				y += 1;
				nextStepFound = true;
			}
			if (i==4 && y<bitMap.getHeight()-1)
			{
				int rgb = bitMap.getRGB(x, y+1);
				if(isBlack(rgb))
					continue;
				else if(x!=bitMap.getWidth()-1)
				{
					int beforeRGB = bitMap.getRGB(x+1, y+1);
					if(!isBlack(beforeRGB))
						continue;
				}
				y += 1;
				nextStepFound = true;
			}
			if (i==5 && y<bitMap.getHeight()-1 && x>0)
			{
				int rgb = bitMap.getRGB(x-1, y+1);
				int beforeRGB = bitMap.getRGB(x, y+1);
				if(isBlack(rgb))
					continue;
				if(!isBlack(beforeRGB))
					continue;
				x -= 1;
				y += 1;
				nextStepFound = true;
			}
			if (i==6 && x>0)
			{
				int rgb = bitMap.getRGB(x-1, y);
				if(isBlack(rgb))
					continue;
				if(y != bitMap.getHeight())
				{
					int beforeRGB = bitMap.getRGB(x-1, y+1);
					if(!isBlack(beforeRGB))
						continue;
				}
				x -= 1;
				nextStepFound = true;
			}

			if (i==7 && y>0 && x>0)
			{
				int rgb = bitMap.getRGB(x-1, y-1);
				int beforeRGB = bitMap.getRGB(x-1, y);
				if(isBlack(rgb))
					continue;
				if(!isBlack(beforeRGB))
					continue;
				x -= 1;
				y -= 1;
				nextStepFound = true;
			}

			if (nextStepFound)
			{
				nextStep.x = x;
				nextStep.y = y;
				path.get(path.size()-1).nextMovement = i;
				lastStep = path.get(path.size()-1);
				stepPath firstStep = path.get(0);
				if(path.size() != 1 )
				{
					if(lastStep.x == firstStep.x && lastStep.y == firstStep.y && lastStep.nextMovement == firstStep.nextMovement)
						return false;
				}
				for (int j=0; j<contourPixel.size(); j++)
				{
					int[] current = contourPixel.get(j);
					if ( current[0]== x && current[1] == y)
					{
						contourPixel.get(j)[2] = 1;
						break;
					}	
				}	
				path.add(nextStep);
				return true;
			}
		}
		System.out.println("erreur contour ouvert");
		return false;
	}

	void smoothing(int index1, int index2, ArrayList<stepPath> path, ArrayList<Segment> segments)
	{
		float epsilon = 1.5f;
		float dmax = 0;
		int indexMax = index1;
		Segment seg = new Segment(path.get(index1).x, path.get(index1).y, path.get(index2).x, path.get(index2).y);
		for(int i=index1+1; i<index2; i++)
		{
			int x = path.get(i).x;
			int y = path.get(i).y;
			float dist = (float)((Math.abs(seg.dx*(y-seg.p1[1]) - seg.dy*(x-seg.p1[0]))) / Math.sqrt(seg.dx*seg.dx + seg.dy*seg.dy));
			if(dist > dmax)
			{
				dmax = dist;
				indexMax = i;
			}
		}
		if(dmax <= epsilon || indexMax == index1)
		{
			segments.add(seg);
			return;
		}
		else
		{
			smoothing(index1, indexMax, path, segments);
			smoothing(indexMax, index2, path, segments);
		}
	}
	void DDATabPixel(Segment seg, BufferedImage img, int numContour)
	{
		int steps = Math.abs(seg.dx) > Math.abs(seg.dy) ? (int)Math.abs(seg.dx) : (int)Math.abs(seg.dy);
		float xInc = seg.dx / (float) steps;
		float yInc = seg.dy / (float) steps;

		float x = seg.p1[0];
		float y = seg.p1[1];
		img.setRGB(Math.round(x), Math.round(y), 255);
		for(int i=1; i<steps; i++)
		{
			img.setRGB(Math.round(x), Math.round(y), 255<<8);
			this.tabPixel[Math.round(y)][Math.round(x)] = new int[]{1,numContour};
			x += xInc;
			y += yInc;
		}
		img.setRGB(Math.round(x), Math.round(y), 255);
	}

	void DDAPointContour(Segment seg, ArrayList<int[]> contourPoint)
	{
		int steps = Math.abs(seg.dx) > Math.abs(seg.dy) ? (int)Math.abs(seg.dx) : (int)Math.abs(seg.dy);
		float xInc = seg.dx / (float) steps;
		float yInc = seg.dy / (float) steps;

		float x = seg.p1[0];
		float y = seg.p1[1];
		for(int i=1; i<steps; i++)
		{
			contourPoint.add(new int[]{Math.round(x),Math.round(y)});
			x += xInc;
			y += yInc;
		}
	}

	int lace (ArrayList<Segment> segments)
	{
		int s=0;
		for(int i=1; i<segments.size(); i++)
		{
			int[] p1 = segments.get(i-1).p1;
			int[] p2 = segments.get(i).p2;
			s += (p2[0] - p1[0]) * (p2[1] + p1[1]);
		}
		return s;
	}

	boolean isOutContour (ArrayList<Segment> segments)
	{
		int width = tabPixel[0].length;
		int px = segments.get(0).p1[0];
		int py = segments.get(0).p1[1];
		int numContour = tabPixel[py][px][1];
		int y = py;
		int inOut = 0;
		for(int x = px+1; x<width-1; x++)
		{
			if(tabPixel[y][x][0] == 1 && tabPixel[y][x][1] != numContour)
			{
				inOut += 1;
			}
		}
		return ((inOut%2) == 0);
	}

	void triContours(ArrayList<ArrayList<Segment>> contours)
	{
		for(int i=0; i<contours.size(); i++)
		{
			ArrayList<Segment> currentSegments = contours.get(i);
			
			for(int j=1; j<currentSegments.size(); j++)
			{
				Segment current = currentSegments.get(j-1);
				for(int k=j+1; k<currentSegments.size()-1; k++)
				{
					Segment test = currentSegments.get(k);
					if(current.p2[0] == test.p1[0] && current.p2[1] == test.p2[1])
					{
						if(k == j)
							break;
						Segment temp = currentSegments.get(j);
						currentSegments.set(k,temp);
						currentSegments.set(j,test);
						break;
					}
				}
			}

		}
	}

	void orientationContours(ArrayList<ArrayList<Segment>> segContours)
	{
		for(int i=0; i<segContours.size(); i++)
		{
			ArrayList<Segment> currentContour = segContours.get(i);
			int s = lace(currentContour);
			boolean isOutOnctour = isOutContour(currentContour);
			if(s<0)
			{
				if(isOutOnctour)
					return;
			}
			else
			{
				if(!isOutOnctour)
					return;
			}
			Segment temp;
			int n = currentContour.size();
			for(int j=0; j<Math.floor(n/2); j++)
			{
				temp = currentContour.get(j);
				currentContour.set(j, currentContour.get(n-1-j));
				currentContour.set(n-1-j, temp);
			}
		}
	}

	ArrayList<ArrayList<int[]>> segmentsToPoints(ArrayList<ArrayList<Segment>> segContours)
	{
		ArrayList<ArrayList<int[]>> allContourPoints = new ArrayList<>();
		for(int i=0; i<segContours.size(); i++)
		{
			ArrayList<Segment> currentSegContour = segContours.get(i);
			ArrayList<int[]> currentPointContour = new ArrayList<>();
			for(int j=0; j<currentSegContour.size(); j++)
			{
				DDAPointContour(currentSegContour.get(j), currentPointContour);
			}
			allContourPoints.add(currentPointContour);
		}
		return allContourPoints;
	}
}