# LOSP Lens camera (app.losp.lens) as the system camera, with LOSP Lens Engine (app.losp.lens.engine),
# both compiled from source by the ROM build (Android.bp at the top of vendor/losp-lens).
# Included from vendor/extra/product.mk, which LineageOS reads for every product.
#
# On by default while vendor/losp-lens is in the tree. To build without it (LineageOS's own camera, Aperture,
# where the device adds it), set TARGET_INCLUDE_LOSP_LENS := false in vendor/lineage/.losp_build_config.mk
# (the LOSP setup wizard's choices) or export TARGET_INCLUDE_LOSP_LENS=false before building.
# TARGET_INCLUDE_LOSP_LENS_ENGINE := false leaves out only the engine (about 205 MB of AI models): the
# camera still works, without the features that need it.
TARGET_INCLUDE_LOSP_LENS ?= true
TARGET_INCLUDE_LOSP_LENS_ENGINE ?= true

ifeq ($(TARGET_INCLUDE_LOSP_LENS),true)
PRODUCT_PACKAGES += LospLens
ifeq ($(TARGET_INCLUDE_LOSP_LENS_ENGINE),true)
PRODUCT_PACKAGES += LospLensEngine
endif
endif
