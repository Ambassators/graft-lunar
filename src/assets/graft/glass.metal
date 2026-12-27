// The glass of the Graft Settings screen (Glass.java). Positions are pixels from the top left of the screen; render
// targets keep GL's row order (bottom row first), so y is turned over only where a texture is read or written.
#include <metal_stdlib>
using namespace metal;

struct Item { // one shape or one line of text
	float4 rect;  // x, y, width, height
	float4 shape; // corner radius, kind (0 text, 1 flat shape, 2 tile, 3 lens, 4 the blurred game), two values of that kind
	float4 color;
	float4 aux;   // text: place in the atlas; flat shape: second colour for the lower edge of the gradient, w = its share
	float4 clip;  // x0, y0, x1, y1
};

struct Scene {
	float2 size;   // of the screen
	float2 origin; // of the screen in the target (GL viewport)
	float2 target; // size of the target
	float2 centre; // the opening animation scales around it
	float2 copyAt; // place of the copy that lenses look at, in the target
	float2 copySize;
	float2 atlas;
	float scale, alpha, unit, fade; // unit = pixels per layout point; fade = height of the soft edge of clip
};

struct Frag {
	float4 pos [[position]];
	float2 p; // before the opening animation
	uint id [[flat]];
};

struct Full {
	float4 pos [[position]];
	float2 uv;
};

constexpr sampler smooth(filter::linear, address::clamp_to_edge);

// ---- blur

vertex Full gfull(uint vid [[vertex_id]]) {
	float2 p = float2((vid << 1) & 2, vid & 2);
	Full o;
	o.pos = float4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);
	o.uv = p;
	return o;
}

fragment float4 ghalf(Full in [[stage_in]], texture2d<float> t [[texture(0)]]) {
	float2 d = 0.5 / float2(t.get_width(), t.get_height());
	return 0.25 * (t.sample(smooth, in.uv + d) + t.sample(smooth, in.uv - d)
		+ t.sample(smooth, in.uv + float2(d.x, -d.y)) + t.sample(smooth, in.uv + float2(-d.x, d.y)));
}

/** One direction of a Gaussian; step = one texel that way, sigma in texels. Two texels per read. */
fragment float4 gblur(Full in [[stage_in]], texture2d<float> t [[texture(0)]], constant float4& u [[buffer(0)]]) {
	float k = -0.5 / (u.z * u.z);
	float4 sum = t.sample(smooth, in.uv);
	float total = 1.0;
	for (int i = 1; i < 14; i += 2) {
		float a = exp(k * i * i), b = exp(k * (i + 1) * (i + 1)), w = a + b;
		float2 d = u.xy * (i + b / w);
		sum += w * (t.sample(smooth, in.uv + d) + t.sample(smooth, in.uv - d));
		total += 2.0 * w;
	}
	return sum / total;
}

// ---- shapes

vertex Frag gvert(uint vid [[vertex_id]], uint iid [[instance_id]], constant Item* items [[buffer(0)]], constant Scene& s [[buffer(1)]]) {
	constant Item& it = items[iid];
	int kind = int(it.shape.y);
	float m = kind == 2 ? 18.0 * s.unit : kind == 3 ? 12.0 * s.unit : kind == 1 && it.shape.x > 0.0 ? 1.0 : 0.0; // room for the shadow or the soft edge
	float2 c = float2(vid & 1, vid >> 1);
	Frag o;
	o.p = it.rect.xy - m + c * (it.rect.zw + 2.0 * m);
	o.id = iid;
	float2 q = s.centre + (o.p - s.centre) * s.scale;
	float2 t = s.origin + float2(q.x, s.size.y - q.y);
	o.pos = float4(t.x / s.target.x * 2.0 - 1.0, 1.0 - t.y / s.target.y * 2.0, 0.0, 1.0);
	return o;
}

/** Distance to a rounded rectangle whose corners flow into the sides (a superellipse, not a circle), and the way out. */
static float edge(float2 p, float2 half_, float r, float n, thread float2& out) {
	float2 q = abs(p) - half_ + r, m = max(q, 0.0);
	float2 way = sign(p + 1e-5);
	if (m.x <= 0.0 || m.y <= 0.0) {
		out = q.x > q.y ? float2(way.x, 0.0) : float2(0.0, way.y);
		return max(q.x, q.y) - r;
	}
	float2 a = pow(m / r, n - 1.0);
	float len = pow(dot(a, m / r), 1.0 / n);
	float2 g = a / pow(len, n - 1.0);
	out = normalize(g) * way;
	return (len - 1.0) * r / length(g); // first order distance: the same edge width all the way round
}

/** How far a ray is moved sideways by a round glass edge of this height; t = 0 where the glass is flat, 1 at the rim. */
static float bend(float t) {
	t = min(t, 0.995);
	return tan(asin(t) - asin(t / 1.5));
}

static float2 look(float2 p, constant Scene& s) { // place in the backdrop textures
	float2 q = s.centre + (p - s.centre) * s.scale;
	return (s.origin + float2(q.x, s.size.y - q.y)) / s.target;
}

static float2 lookCopy(float2 p, constant Scene& s) {
	float2 q = s.centre + (p - s.centre) * s.scale;
	return (s.origin + float2(q.x, s.size.y - q.y) - s.copyAt) / s.copySize;
}

/**
 * What the glass makes of the picture behind it: black becomes a dark grey, white a middle one that white text can still be
 * read on, and the colours stay.
 */
static float3 tone(float3 c) {
	float l = dot(c, float3(0.2126, 0.7152, 0.0722));
	float y = 0.14 + 0.42 * (1.0 - exp(-1.7 * l)) / 0.8173;
	return saturate(y * mix(float3(0.98, 0.98, 1.10), float3(1.0), saturate(3.0 * l)) + (c - l) * 0.72);
}

static float grain(float2 p) {
	return fract(52.9829189 * fract(dot(p, float2(0.06711056, 0.00583715)))) - 0.5;
}

fragment float4 gfrag(Frag in [[stage_in]], constant Item* items [[buffer(0)]], constant Scene& s [[buffer(1)]],
		texture2d<float> soft [[texture(0)]], texture2d<float> clear [[texture(1)]], texture2d<float> copy [[texture(2)]],
		texture2d<float> atlas [[texture(3)]]) {
	constant Item& it = items[in.id];
	int kind = int(it.shape.y);
	float2 p = in.p;
	float a = s.alpha;
	if (kind == 4) {
		return float4(clear.sample(smooth, look(p, s)).rgb * (1.0 - it.color.a), a * it.aux.w);
	}
	{
		float4 c = it.clip;
		a *= step(c.x, p.x) * step(p.x, c.z) * smoothstep(c.y, c.y + s.fade, p.y) * (1.0 - smoothstep(c.w - s.fade, c.w, p.y));
	}
	if (kind == 0) {
		float2 uv = (it.aux.xy + p - it.rect.xy) / s.atlas;
		return float4(it.color.rgb, it.color.a * a * atlas.sample(smooth, uv).r);
	}
	const float2 light = float2(-0.50, -0.866);
	float u = s.unit;
	float2 half_ = it.rect.zw * 0.5, mid = it.rect.xy + half_, r = p - mid, n;
	float d = edge(r, half_, it.shape.x, kind == 2 ? it.shape.z : 2.0, n);
	float px = 1.0 / s.scale, in_ = clamp(0.5 - d / px, 0.0, 1.0);
	float facing = dot(n, light);

	if (kind == 1) { // z = lit rim, w = shade along the upper inside edge, as of something let into the glass
		float3 c = mix(it.color.rgb, it.aux.rgb, it.aux.w * saturate(r.y / it.rect.w + 0.5));
		float al = it.color.a;
		float line = saturate(1.0 - abs(d + 0.5 * u) / max(0.75 * u, 0.8));
		float lit = it.shape.z * line * (0.22 + 0.78 * pow(abs(facing), 1.5) * (facing > 0.0 ? 1.0 : 0.55));
		float dark = it.shape.w * saturate(1.0 + d / (3.0 * u)) * saturate(0.35 + facing);
		float cover = 1.0 - (1.0 - al) * (1.0 - dark);
		c = cover > 0.0 ? c * al * (1.0 - dark) / cover : c;
		cover += (1.0 - cover) * lit;
		c = mix(c, float3(1.0), cover > 0.0 ? lit / cover : 0.0);
		return float4(c, cover * in_ * a);
	}

	if (kind == 2) { // w = lit up (under the mouse, pressed); colour and its alpha = a coat of paint, for a filled tile
		float show = it.aux.w;
		float shadow = 0.0;
		if (in_ < 1.0) { // a thin dark line that parts the glass from a bright picture, and next to no shadow
			shadow = 0.34 * saturate(1.0 - d / (0.9 * u)) + 0.07 * exp(-pow(max(d, 0.0) / (8.0 * u), 2.0)) * smoothstep(17.0 * u, 9.0 * u, d);
		}
		if (in_ <= 0.0) {
			return float4(0.0, 0.0, 0.0, shadow * a * show);
		}
		// The edge is a quarter of a circle. Light that enters there leaves far to the inside, at the rim itself from past
		// the middle of the tile: its colours run around the whole edge, upside down.
		float deep = min(half_.x, half_.y), band = min(20.0 * u, 0.70 * deep), t = saturate(1.0 + d / band);
		float2 q = p - n * (1.45 * deep * (1.0 - sqrt(max(1.0 - t * t, 0.0))));
		float3 c = tone(soft.sample(smooth, look(q, s)).rgb);
		float t2 = t * t, up = abs(n.y);
		c *= 1.0 + 0.30 * t2 * t2 - 0.10 * saturate(4.0 * t2 * (1.0 - t2)) * (1.0 - 0.5 * up);
		c += 0.05 * it.shape.w;
		float3 lively = saturate(c * 1.35 + 0.10); // the line the light draws takes on the colour it runs through
		float line = saturate(1.15 - abs(d + 0.5 * u) / max(0.55 * u, 0.75));
		float lit = 0.12 + (n.y < 0.0 ? 0.80 : 0.66) * up * up * up + 0.10 * it.shape.w;
		c = mix(c, mix(lively, float3(1.0), 0.45 + 0.35 * up), line * lit);
		c = mix(c, it.color.rgb, it.color.a);
		c += grain(in.pos.xy) / 255.0;
		float cover = in_ + (1.0 - in_) * shadow; // over its own shadow where the edge is only partly covered
		return float4(c * in_ / cover, cover * a * show);
	}

	// A lens: z = how clear it is (0 = a plain white knob), w = how much it magnifies. Colour = that of the clear glass,
	// alpha = share of the colour.
	float show = it.aux.w;
	float2 away;
	float ds = edge(r - float2(0.0, 1.6 * u), half_, it.shape.x, 2.0, away);
	float shadow = mix(0.34, 0.20, it.shape.z) * exp(-pow(max(ds + 1.5 * u, 0.0) / (4.0 * u), 2.0)) * smoothstep(12.0 * u, 7.0 * u, d);
	float cover = in_ + (1.0 - in_) * shadow;
	if (in_ <= 0.0) {
		return float4(0.0, 0.0, 0.0, shadow * a * show);
	}
	// At rest only the rim itself bends, so a label under the lens stays as it is; moving, the glass swells.
	float depth = min(half_.x, half_.y) * mix(0.20, 0.62, max(it.shape.w, 1.0 - it.shape.z)), t = saturate(1.0 + d / depth), move = depth * bend(t);
	float2 q = mid + r * (1.0 - 0.14 * it.shape.w) - n * move;
	float3 c;
	c.r = copy.sample(smooth, lookCopy(q + n * move * 0.10, s)).r;
	c.g = copy.sample(smooth, lookCopy(q, s)).g;
	c.b = copy.sample(smooth, lookCopy(q - n * move * 0.10, s)).b;
	c = mix(c, it.color.rgb, it.color.a) + 0.10 * t * t * (0.3 + 0.7 * abs(facing));
	float line = saturate(1.0 - abs(d + 0.55 * u) / max(0.75 * u, 0.8));
	c = mix(c, float3(1.0), line * (0.18 + (n.y < 0.0 ? 0.70 : 0.50) * abs(n.y * n.y * n.y)));
	float3 knob = float3(0.985) - 0.055 * saturate(r.y / it.rect.w + 0.5) - 0.06 * saturate(1.0 + d / (1.2 * u)) * saturate(-facing);
	c = mix(knob, c, it.shape.z);
	return float4(c * in_ / cover, cover * a * show);
}
