#include <libraw/libraw.h>
#include <cstdio>
// usage: rafdecode in.raf out.u16  (linear ProPhoto uint16, camera WB, no auto-bright)
// Prints LibRaw metadata used for the T8 path verification (WB gains, colour
// matrix sums, crop/margins, levels) to stdout as META lines.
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
  const auto& id = lr.imgdata;
  printf("META sizes raw=%dx%d visible=%dx%d top_margin=%d left_margin=%d\n",
         id.sizes.raw_width, id.sizes.raw_height, id.sizes.width, id.sizes.height,
         id.sizes.top_margin, id.sizes.left_margin);
  printf("META cam_mul=[%.4f %.4f %.4f %.4f] pre_mul=[%.4f %.4f %.4f %.4f]\n",
         id.color.cam_mul[0], id.color.cam_mul[1], id.color.cam_mul[2], id.color.cam_mul[3],
         id.color.pre_mul[0], id.color.pre_mul[1], id.color.pre_mul[2], id.color.pre_mul[3]);
  printf("META black=%u data_maximum=%u maximum=%u fnorm=%.4f\n",
         id.color.black, id.color.data_maximum, id.color.maximum, id.color.fnorm);
  // colour matrix (cam_xyz[c][x]: camera channel c -> XYZ row x) row sums as sanity
  for (int r = 0; r < 3; ++r)
    printf("META cam_xyz_row%d=[%.4f %.4f %.4f]\n", r,
           id.color.cam_xyz[0][r], id.color.cam_xyz[1][r], id.color.cam_xyz[2][r]);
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
