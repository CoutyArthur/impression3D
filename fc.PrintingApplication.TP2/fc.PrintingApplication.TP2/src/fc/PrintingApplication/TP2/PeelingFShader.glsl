in float v_z; 

uniform sampler2D u_prev;

out vec4 o_color;

void main() { 
    float prev = texelFetch(u_prev, ivec2(gl_FragCoord.xy), 0).r; 
    if (v_z <= prev) 
        discard; 
    o_color = vec4(v_z, 0.0, 0.0, 0.0); 
};