/**
 * 登录页星云：用显卡逐像素计算。颜色只沿一条色带变化（越浓越亮），避免多种颜色混在一起发灰。
 * 返回 null 表示浏览器不支持 WebGL，此时背景只剩纯色与星尘。
 */

const VERTEX = 'attribute vec2 p; void main() { gl_Position = vec4(p, 0.0, 1.0); }'

const FRAGMENT = `
precision highp float;
uniform vec2 size;
uniform vec2 light;   // 光的位置，像素，原点在左下
uniform float radius; // 光斑半径，像素
uniform float time;
uniform float dark;

float hash(vec2 p) {
  p = fract(p * vec2(123.34, 456.21));
  p += dot(p, p + 45.32);
  return fract(p.x * p.y);
}

float noise(vec2 p) {
  vec2 i = floor(p), f = fract(p);
  vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
  return mix(mix(hash(i), hash(i + vec2(1, 0)), u.x), mix(hash(i + vec2(0, 1)), hash(i + vec2(1, 1)), u.x), u.y);
}

const mat2 TURN = mat2(0.8, 0.6, -0.6, 0.8);

float fbm(vec2 p) {
  float sum = 0.0, amp = 0.5;
  for (int i = 0; i < 6; i++) { sum += amp * noise(p); p = TURN * p * 2.03 + 17.0; amp *= 0.5; }
  return sum;
}

// 把噪声的中线折成山脊，得到发亮的细丝
float ridges(vec2 p) {
  float sum = 0.0, amp = 0.55, carry = 1.0;
  for (int i = 0; i < 5; i++) {
    float n = 1.0 - abs(noise(p) * 2.0 - 1.0);
    n *= n;
    sum += n * amp * carry;
    carry = clamp(n * 1.6, 0.0, 1.0);
    p = TURN * p * 2.1 + 9.0;
    amp *= 0.5;
  }
  return sum;
}

void main() {
  vec2 uv = (gl_FragCoord.xy - 0.5 * size) / size.y;
  vec2 p = uv * 2.15 + vec2(3.7, 1.9);
  float t = time * 0.012;

  vec2 warp = vec2(fbm(p + vec2(t, 3.1)), fbm(p + vec2(7.7, -t))) - 0.5;
  vec2 q = p + warp * 1.1;
  float gas = fbm(q * 1.25 + vec2(2.0, t));
  float silk = ridges(q * 1.7 + vec2(-t, 4.0));
  float dust = ridges(q * 1.15 + vec2(11.0, 2.0) + warp);

  // 沿斜向的银道分布，两侧自然散开
  float band = dot(uv, normalize(vec2(0.34, 1.0)));
  float shape = exp(-band * band * 2.4) * 0.6 + 0.4;

  float body = clamp((gas * (0.74 + shape * 0.46) - 0.20) / 0.62, 0.0, 1.0);
  float d = body * body * (1.7 - 0.7 * body); // 边缘缓慢散开，不留轮廓线
  d *= mix(1.0, 0.22, smoothstep(0.30, 0.95, dust));
  float glow = d * (0.52 + 1.45 * silk);

  float away = distance(gl_FragCoord.xy, light) / radius;
  float beam = exp(-away * away * 3.9);
  float spot = exp(-away * away * 16.0);

  vec3 color;
  if (dark > 0.5) {
    vec3 gasColor = vec3(0.03, 0.10, 0.34) * smoothstep(0.0, 0.30, glow);
    gasColor += vec3(0.00, 0.34, 0.46) * smoothstep(0.16, 0.62, glow);
    gasColor += vec3(0.16, 0.62, 0.42) * smoothstep(0.45, 1.05, glow);
    gasColor += vec3(0.62, 0.42, 0.40) * smoothstep(0.86, 1.45, glow);
    color = vec3(0.006, 0.008, 0.015);
    color += gasColor * (0.010 + 1.12 * beam);
    color += vec3(0.02, 0.09, 0.13) * beam * 0.55 + vec3(0.45, 0.85, 0.90) * spot * 0.075;
    color = 1.0 - exp(-color * 1.45); // 高光柔和收口，不糊成一片
  } else {
    vec3 ink = mix(vec3(0.66, 0.76, 0.98), vec3(0.50, 0.82, 0.96), smoothstep(0.05, 0.45, glow));
    ink = mix(ink, vec3(0.45, 0.88, 0.76), smoothstep(0.4, 1.0, glow));
    color = mix(vec3(0.862, 0.882, 0.910), vec3(1.0), clamp(beam * 1.15, 0.0, 1.0));
    color = mix(color, ink, clamp(glow * 0.78, 0.0, 0.7) * (0.03 + 0.97 * beam));
  }
  color += (hash(gl_FragCoord.xy + fract(time)) - 0.5) / 255.0; // 打散色带
  gl_FragColor = vec4(color, 1.0);
}`

export interface NebulaFrame { x: number; y: number; radius: number; time: number; dark: boolean }

export function createNebula(canvas: HTMLCanvasElement): ((f: NebulaFrame) => void) | null {
  const gl = canvas.getContext('webgl', { antialias: false, alpha: false, powerPreference: 'low-power' })
  if (!gl) return null
  const program = gl.createProgram()
  for (const [type, source] of [[gl.VERTEX_SHADER, VERTEX], [gl.FRAGMENT_SHADER, FRAGMENT]] as const) {
    const shader = gl.createShader(type)
    if (!shader) return null
    gl.shaderSource(shader, source)
    gl.compileShader(shader)
    gl.attachShader(program, shader)
  }
  gl.linkProgram(program)
  if (!gl.getProgramParameter(program, gl.LINK_STATUS)) return null
  gl.useProgram(program)
  gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer())
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW)
  const position = gl.getAttribLocation(program, 'p')
  gl.enableVertexAttribArray(position)
  gl.vertexAttribPointer(position, 2, gl.FLOAT, false, 0, 0)
  const at = (name: string) => gl.getUniformLocation(program, name)
  const u = { size: at('size'), light: at('light'), radius: at('radius'), time: at('time'), dark: at('dark') }

  return ({ x, y, radius, time, dark }) => {
    // 气体本身是柔的，按 0.8 倍分辨率画再放大看不出差别，省一截显卡开销
    const scale = 0.8
    const w = Math.round(innerWidth * scale)
    const h = Math.round(innerHeight * scale)
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w
      canvas.height = h
      gl.viewport(0, 0, w, h)
    }
    gl.uniform2f(u.size, w, h)
    gl.uniform2f(u.light, x * scale, h - y * scale)
    gl.uniform1f(u.radius, radius * scale)
    gl.uniform1f(u.time, time)
    gl.uniform1f(u.dark, dark ? 1 : 0)
    gl.drawArrays(gl.TRIANGLES, 0, 3)
  }
}
