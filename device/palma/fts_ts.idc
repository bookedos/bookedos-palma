# Palma touch controller (fts_ts). Its axes are the panel's native landscape frame (X 0..1648, Y 0..824), while
# SurfaceFlinger shows the UI in portrait (ro.surface_flinger.primary_display_orientation=ORIENTATION_270). Android
# rotates the touch axes by touch.orientation before mapping them onto the display, so it takes the same rotation as
# the display (Palma device layer, 2026-11-19).
touch.deviceType = touchScreen
touch.orientationAware = 1
touch.orientation = ORIENTATION_270
