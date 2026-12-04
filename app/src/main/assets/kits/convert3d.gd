extends SceneTree
# arin-3d: any 3D model Godot can read (FBX, glTF/GLB, OBJ) -> one GLB with skeleton, skin, face shapes,
# animations and textures. Usage: godot --headless --script convert.gd -- IN OUT
func _init():
	var a := OS.get_cmdline_user_args()
	if a.size() < 2:
		printerr("usage: -- IN OUT")
		quit(2)
		return
	var src: String = a[0]
	var out: String = a[1]
	var ext := src.get_extension().to_lower()
	var root: Node = null
	if ext == "fbx":
		var fd := FBXDocument.new()
		var fs := FBXState.new()
		var e := fd.append_from_file(src, fs)
		if e != OK:
			printerr("ARIN3D_FAIL: couldn't read the FBX (error %d)" % e)
			quit(1)
			return
		root = fd.generate_scene(fs)
	elif ext == "gltf" or ext == "glb":
		var gd := GLTFDocument.new()
		var gs := GLTFState.new()
		var e2 := gd.append_from_file(src, gs)
		if e2 != OK:
			printerr("ARIN3D_FAIL: couldn't read the glTF (error %d)" % e2)
			quit(1)
			return
		root = gd.generate_scene(gs)
	else:
		printerr("ARIN3D_FAIL: this converter can't read .%s" % ext)
		quit(1)
		return
	if root == null:
		printerr("ARIN3D_FAIL: the model came out empty")
		quit(1)
		return
	var outdoc := GLTFDocument.new()
	var outstate := GLTFState.new()
	var e3 := outdoc.append_from_scene(root, outstate)
	if e3 != OK:
		printerr("ARIN3D_FAIL: couldn't convert the scene (error %d)" % e3)
		quit(1)
		return
	var e4 := outdoc.write_to_filesystem(outstate, out)
	if e4 != OK:
		printerr("ARIN3D_FAIL: couldn't write the GLB (error %d)" % e4)
		quit(1)
		return
	print("ARIN3D_OK ", out)
	quit(0)
