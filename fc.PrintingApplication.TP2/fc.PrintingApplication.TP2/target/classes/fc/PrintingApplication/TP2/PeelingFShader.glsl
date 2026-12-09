uniform sampler2D u_prevLayer;

out vec4 out_FragColor;

void main()
{
	float prevDepth = texelFetch(u_prevLayer, ivec2(gl_FragCoord.xy), 0).r;

	if (gl_FragCoord.z <= prevDepth)
		discard;

	out_FragColor = vec4(gl_FragCoord.z, 0.0, 0.0, 0.0);
}