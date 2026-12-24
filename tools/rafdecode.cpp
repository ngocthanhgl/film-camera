#include <libraw/libraw.h>
#include <cstdio>
// usage: rafdecode file.RAF out.u16  (linear ProPhoto uint16, camera WB, no auto-bright)
int main(int argc, char** argv) {
  if (argc < 3) { printf("usage: rafdecode in.raf out.u16\n"); return 2; }
  LibRaw lr;
  if (lr.open_file(argv[1])) { printf("open failed\n"); return 1; }
  auto& p = lr.imgdata.params;
  p.output_color = LIBRAW_COLORSPACE_ProPhotoRGB;
  p.use_camera_wb = 1;
  p.no_auto_bright = 1;
  p.output_bps = 16;
  p.gamm[0] = 1; p.gamm[1] = 1;
  if (lr.unpack()) { printf("unpack failed\n"); return 1; }
  if (lr.dcraw_process()) { printf("dcraw_process failed\n"); return 1; }
  int errc = 0;
  libraw_processed_image_t* img = lr.dcraw_make_mem_image(&errc);
  if (!img) { printf("process failed\n"); return 1; }
  FILE* f = fopen(argv[2], "wb");
  if (!f) return 1;
  fwrite(img->data, 1, img->data_size, f);
  fclose(f);
  printf("w=%d h=%d colors=%d bits=%d type=%d\n", img->width, img->height,
         img->colors, img->bits, img->type);
  return 0;
}
