"""Generate one realistic Meera character with MPFB (MakeHuman, CC0 assets) and export a GLB with:
- game_engine rig (skinned), clothes, hair, eyes, brows, lashes, teeth
- face shape keys ("fu_*": blink, smile, mouth shapes, brows...) carried onto brows and lashes
- body shape keys ("fig_*": heavy, slim, curvy, bust, shoulders) carried onto the clothes and hair
Usage: python3 gen_human.py <preset.json> <out.glb>
"""
import sys, os, json, glob
import bpy, bmesh
import numpy as np

P = 'bl_ext.user_default.mpfb'
bpy.ops.preferences.addon_enable(module=P)
import importlib
HumanService = importlib.import_module(P + '.services.humanservice').HumanService
TargetService = importlib.import_module(P + '.services.targetservice').TargetService
LocationService = importlib.import_module(P + '.services.locationservice').LocationService

preset = json.load(open(sys.argv[1]))
out = sys.argv[2]
TDIR = LocationService.get_mpfb_data('targets')

for o in list(bpy.data.objects):
    bpy.data.objects.remove(o, do_unlink=True)


def pheno(over):
    p = TargetService.get_default_macro_info_dict()
    for k, v in over.items():
        p[k] = v
    return p


base_pheno = pheno(preset['phenotype'])
# a pleasant, balanced face and slim neck (applied to every preset, the preset can add more)
BEAUTY = [('l-eye-scale-incr', 0.35), ('r-eye-scale-incr', 0.35), ('l-eye-height2-incr', 0.3), ('r-eye-height2-incr', 0.3),
          ('mouth-upperlip-volume-incr', 0.45), ('mouth-lowerlip-volume-incr', 0.55), ('mouth-angles-up', 0.25),
          ('mouth-cupidsbow-incr', 0.4), ('nose-scale-horiz-decr', 0.35), ('nose-point-width-decr', 0.4),
          ('nose-nostrils-width-decr', 0.3), ('nose-scale-vert-decr', 0.15), ('chin-width-decr', 0.3), ('chin-prominent-incr', 0.15),
          ('head-oval', 0.6), ('head-fat-decr', 0.35), ('l-cheek-bones-incr', 0.35), ('r-cheek-bones-incr', 0.35),
          ('l-cheek-volume-decr', 0.2), ('r-cheek-volume-decr', 0.2), ('neck-scale-horiz-decr', 0.25),
          ('l-eye-bag-decr', 0.5), ('r-eye-bag-decr', 0.5)]
info = {
    'phenotype': base_pheno, 'rig': 'game_engine',
    'eyes': 'high-poly/high-poly.mhclo',
    'eyebrows': preset.get('eyebrows', 'eyebrow010/eyebrow010.mhclo'),
    'eyelashes': preset.get('eyelashes', 'eyelashes02/eyelashes02.mhclo'),
    'teeth': 'teeth_base/teeth_base.mhclo', 'tongue': '',
    'hair': preset.get('hair', 'long01/long01.mhclo'), 'proxy': '', 'targets': [{'target': t, 'value': v} for t, v in (BEAUTY + preset.get('targets', []))],
    'clothes': preset.get('clothes', ['female_casualsuit01/female_casualsuit01.mhclo', 'shoes06/shoes06.mhclo']),
    'skin_mhmat': preset['skin'], 'skin_material_type': 'MAKESKIN', 'eyes_material_type': 'MAKESKIN',
    'skin_material_settings': {}, 'eyes_material_settings': {}, 'expressions': [],
}
settings = HumanService.get_default_deserialization_settings()
settings.update({'subdiv_levels': 0, 'detailed_helpers': False, 'override_skin_model': 'MAKESKIN', 'feet_on_ground': False})
body = HumanService.deserialize_from_dict(info, settings)
rig = body.parent
bpy.context.view_layer.update()

HumanService.refit(body)  # fit clothes, hair and lashes to the final body shape
others = [o for o in bpy.data.objects if o.type == 'MESH' and o is not body]


def coords(obj, evaluated=False):
    if evaluated:
        dg = bpy.context.evaluated_depsgraph_get()
        ev = obj.evaluated_get(dg)
        me = ev.to_mesh()
        a = np.empty(len(me.vertices) * 3, dtype=np.float32); me.vertices.foreach_get('co', a)
        ev.to_mesh_clear()
        return a.reshape(-1, 3)
    a = np.empty(len(obj.data.vertices) * 3, dtype=np.float32)
    obj.data.vertices.foreach_get('co', a)
    return a.reshape(-1, 3)


# 1) bake the phenotype into the mesh
with bpy.context.temp_override(object=body, active_object=body, selected_objects=[body]):
    bpy.ops.object.shape_key_remove(all=True, apply_mix=True)
base_co = coords(body)
body.shape_key_add(name='Basis', from_mix=False)

# 2) figure keys from other phenotypes (same topology) and detail targets
def add_key_from_coords(obj, name, co):
    k = obj.shape_key_add(name=name, from_mix=False)
    k.data.foreach_set('co', co.astype(np.float32).ravel())
    k.slider_min, k.slider_max = 0.0, 1.0
    return k

def pheno_delta(over):
    p = dict(base_pheno); p.update(over)
    h = HumanService.create_human(mask_helpers=False, detailed_helpers=False, extra_vertex_groups=False,
                                  feet_on_ground=False, scale=0.1, macro_detail_dict=p)
    with bpy.context.temp_override(object=h, active_object=h, selected_objects=[h]):
        bpy.ops.object.shape_key_remove(all=True, apply_mix=True)
    co = coords(h)
    bpy.data.objects.remove(h, do_unlink=True)
    # keep the feet where they are
    co[:, 2] += base_co[:, 2].min() - co[:, 2].min()
    return co

for name, over in [('fig_heavy', {'weight': 1.0}), ('fig_slim', {'weight': 0.0}),
                   ('fig_bust', {'cupsize': min(1.0, base_pheno['cupsize'] + 0.4)}),
                   ('fig_muscle', {'muscle': 1.0})]:
    add_key_from_coords(body, name, pheno_delta(over))

def target_delta(files_weights):
    total = base_co.copy()
    for f, w in files_weights:
        k = TargetService.load_target(body, os.path.join(TDIR, f), weight=0.0, name='tmp')
        a = np.empty(len(k.data) * 3, dtype=np.float32); k.data.foreach_get('co', a)
        total += (a.reshape(-1, 3) - base_co) * w
        body.shape_key_remove(k)
    return total

add_key_from_coords(body, 'fig_curvy', target_delta([
    ('hip/hip-scale-horiz-incr.target.gz', 0.8), ('buttocks/buttocks-volume-incr.target.gz', 1.0),
    ('torso/measure-hips-circ-incr.target.gz', 0.8), ('torso/measure-waist-circ-decr.target.gz', 0.7)]))
add_key_from_coords(body, 'fig_shoulders', target_delta([('torso/measure-shoulder-dist-incr.target.gz', 1.0)]))

# 3) face expression units for the dominant ancestry
race = max(base_pheno['race'], key=base_pheno['race'].get)
face_keys = []
for f in sorted(glob.glob(os.path.join(TDIR, 'expression', 'units', race, '*.target.gz'))):
    n = 'fu_' + os.path.basename(f).replace('.target.gz', '')
    TargetService.load_target(body, f, weight=0.0, name=n)
    face_keys.append(n)
for k in body.data.shape_keys.key_blocks:
    k.value = 0.0

# 4) delete helper geometry and skin hidden under clothes (the MASK modifiers' groups)
to_delete = set()
vg_index = {vg.name: vg.index for vg in body.vertex_groups}
for m in list(body.modifiers):
    if m.type != 'MASK':
        continue
    gi = vg_index.get(m.vertex_group)
    members = set()
    if gi is not None:
        for v in body.data.vertices:
            for g in v.groups:
                if g.group == gi and g.weight > 0.5:
                    members.add(v.index); break
    if m.invert_vertex_group:
        to_delete |= members            # hides the group
    else:
        to_delete |= set(range(len(body.data.vertices))) - members  # keeps only the group
    body.modifiers.remove(m)
bm = bmesh.new(); bm.from_mesh(body.data)
bm.verts.ensure_lookup_table()
bmesh.ops.delete(bm, geom=[bm.verts[i] for i in sorted(to_delete)], context='VERTS')
bm.to_mesh(body.data); bm.free()
body.data.update()
print('deleted', len(to_delete), 'body verts now', len(body.data.vertices))

# 5) carry the body's shape keys onto the parts that sit on it
fig_keys = [k.name for k in body.data.shape_keys.key_blocks if k.name.startswith('fig_')]

def transfer(obj, names):
    sd = obj.modifiers.new('sd', 'SURFACE_DEFORM')
    sd.target = body
    sd.falloff = 4.0
    with bpy.context.temp_override(object=obj, active_object=obj, selected_objects=[obj]):
        bpy.ops.object.surfacedeform_bind(modifier='sd')
    for m in obj.modifiers:
        if m.type == 'ARMATURE': m.show_viewport = False
    if not obj.data.shape_keys:
        obj.shape_key_add(name='Basis', from_mix=False)
    rest = coords(obj, evaluated=True)
    for n in names:
        body.data.shape_keys.key_blocks[n].value = 1.0
        bpy.context.view_layer.update()
        co = coords(obj, evaluated=True)
        body.data.shape_keys.key_blocks[n].value = 0.0
        if np.abs(co - rest).max() < 1e-5:
            continue
        add_key_from_coords(obj, n, coords(obj) + (co - rest))
    obj.modifiers.remove(sd)
    for m in obj.modifiers:
        if m.type == 'ARMATURE': m.show_viewport = True
    bpy.context.view_layer.update()

for o in others:
    nm = o.name.lower()
    if 'eyebrow' in nm or 'eyelash' in nm:
        transfer(o, face_keys)
    elif 'high-poly' in nm or 'teeth' in nm or 'eye' in nm:
        continue
    else:  # clothes, shoes, hair
        transfer(o, fig_keys)
    print('transferred', o.name, len(o.data.shape_keys.key_blocks) - 1 if o.data.shape_keys else 0)

# 5b) split two-piece outfits into a top and a bottom (separate materials, so each can be restyled)
import cv2
from PIL import Image, ImageDraw

def face_components(me):
    parent = list(range(len(me.vertices)))
    def find(a):
        while parent[a] != a:
            parent[a] = parent[parent[a]]; a = parent[a]
        return a
    for e in me.edges:
        a, b = find(e.vertices[0]), find(e.vertices[1])
        if a != b: parent[a] = b
    return [find(p.vertices[0]) for p in me.polygons]

def keep_faces(obj, keep):
    bm = bmesh.new(); bm.from_mesh(obj.data); bm.faces.ensure_lookup_table()
    bmesh.ops.delete(bm, geom=[f for f in bm.faces if not keep[f.index]], context='FACES')
    bm.to_mesh(obj.data); bm.free(); obj.data.update()

def material_image(mat):
    for n in mat.node_tree.nodes:
        if n.type == 'TEX_IMAGE' and n.image and 'normal' not in n.image.name.lower() and 'ao' not in n.image.name.lower().split('_')[-1]:
            return n
    return None

def clean_print(obj, mat):
    # remove logos and prints from the part of the texture this piece uses (fills them with the surrounding fabric)
    node = material_image(mat)
    if not node: return
    img = node.image
    w, h = img.size
    px = np.empty(w * h * 4, dtype=np.float32); img.pixels.foreach_get(px)
    rgba = (px.reshape(h, w, 4) * 255).astype(np.uint8)
    region = Image.new('L', (w, h), 0); dr = ImageDraw.Draw(region)
    uv = obj.data.uv_layers.active.data
    for poly in obj.data.polygons:
        pts = [(uv[li].uv[0] * w, uv[li].uv[1] * h) for li in poly.loop_indices]
        dr.polygon(pts, fill=255)
    region = np.array(region) > 0
    if region.sum() < 100: return
    rgb = rgba[..., :3].astype(np.int16)
    med = np.median(rgb[region], axis=0)
    blur = cv2.medianBlur(rgba[..., :3], 31).astype(np.int16)
    dev = np.abs(rgb - blur).sum(-1)
    far = np.abs(rgb - med).sum(-1)
    mask = (region & ((dev > 70) | (far > 140))).astype(np.uint8) * 255
    mask = cv2.dilate(mask, np.ones((7, 7), np.uint8))
    fixed = cv2.inpaint(np.ascontiguousarray(rgba[..., :3]), mask, 9, cv2.INPAINT_TELEA)
    rgba[..., :3] = np.where(region[..., None], fixed, rgba[..., :3])
    new = bpy.data.images.new(img.name + '_clean', w, h, alpha=True)
    new.pixels.foreach_set((rgba.astype(np.float32) / 255).ravel())
    new.file_format = 'PNG'; new.pack()
    node.image = new

waist = (rig.matrix_world @ rig.data.bones['spine_01'].head_local).z + 0.03
for o in [o for o in others if 'suit' in o.name.lower()]:
    comps = face_components(o.data)
    mw = o.matrix_world
    zsum, cnt = {}, {}
    for p, c in zip(o.data.polygons, comps):
        zsum[c] = zsum.get(c, 0) + (mw @ p.center).z; cnt[c] = cnt.get(c, 0) + 1
    upper = {c for c in zsum if zsum[c] / cnt[c] > waist}
    print('components', o.name, len(zsum), 'waist', round(waist, 3), sorted((round(zsum[c] / cnt[c], 2), cnt[c]) for c in zsum)[:12])
    is_top = [c in upper for c in comps]
    if all(is_top) or not any(is_top):
        continue
    bottom = o.copy(); bottom.data = o.data.copy(); bpy.context.collection.objects.link(bottom)
    keep_faces(o, is_top); keep_faces(bottom, [not t for t in is_top])
    basename = o.name.split('.')[-1]
    for part, suffix in ((o, '_top'), (bottom, '_bottom')):
        m = part.data.materials[0].copy(); m.name = part.data.materials[0].name.split('.')[-1] + suffix
        part.data.materials[0] = m
        part.name = basename + suffix
    clean_print(o, o.data.materials[0])
    others.append(bottom)
    print('split', o.name, bottom.name)

# all shape keys start at 0 (the app drives them)
for o in bpy.data.objects:
    if o.type == 'MESH' and o.data.shape_keys:
        for k in o.data.shape_keys.key_blocks:
            k.value = 0.0

# 6) names the app looks for
body.name = 'Body'
for o in others:
    o.name = o.name.replace('Human.', '')
    for m in o.data.materials:
        if m: m.name = m.name.replace('Human.', '')
if body.data.materials: body.data.materials[0].name = 'skin'
rig.name = 'Rig'


bpy.ops.export_scene.gltf(filepath=out, export_format='GLB', export_skins=True, export_morph=True,
                          export_morph_normal=False, export_apply=False, export_yup=True,
                          export_image_format='AUTO', export_extras=False)
print('WROTE', out, os.path.getsize(out), 'face keys', len(face_keys), 'fig keys', fig_keys)
