#include <Uefi.h>
#include <Library/UefiBootServicesTableLib.h>
#include <Library/IoLib.h>
#include <Library/MemoryAllocationLib.h>
#include <Library/BaseMemoryLib.h>
#include <Protocol/GraphicsOutput.h>

#define MINE_RISC_CRAFT_FB_BASE  0x30000000ULL
#define MINE_RISC_CRAFT_WIDTH    640
#define MINE_RISC_CRAFT_HEIGHT   480
#define MINE_RISC_CRAFT_STRIDE   (MINE_RISC_CRAFT_WIDTH * 4)
#define MINE_RISC_CRAFT_SIZE     (MINE_RISC_CRAFT_STRIDE * MINE_RISC_CRAFT_HEIGHT)

STATIC EFI_GRAPHICS_OUTPUT_PROTOCOL_MODE mMode;
STATIC EFI_GRAPHICS_OUTPUT_MODE_INFORMATION mInfo;
STATIC EFI_GRAPHICS_OUTPUT_PROTOCOL mGop;
STATIC EFI_HANDLE mHandle = NULL;

STATIC
EFI_STATUS
EFIAPI
GopQueryMode (
  IN  EFI_GRAPHICS_OUTPUT_PROTOCOL          *This,
  IN  UINT32                                ModeNumber,
  OUT UINTN                                 *SizeOfInfo,
  OUT EFI_GRAPHICS_OUTPUT_MODE_INFORMATION  **Info
  )
{
  if ((This == NULL) || (SizeOfInfo == NULL) || (Info == NULL) || (ModeNumber != 0)) {
    return EFI_INVALID_PARAMETER;
  }

  *Info = AllocateCopyPool (sizeof (mInfo), &mInfo);
  if (*Info == NULL) {
    return EFI_OUT_OF_RESOURCES;
  }

  *SizeOfInfo = sizeof (mInfo);
  return EFI_SUCCESS;
}

STATIC
EFI_STATUS
EFIAPI
GopSetMode (
  IN EFI_GRAPHICS_OUTPUT_PROTOCOL  *This,
  IN UINT32                        ModeNumber
  )
{
  EFI_GRAPHICS_OUTPUT_BLT_PIXEL  Black;

  if ((This == NULL) || (ModeNumber != 0)) {
    return EFI_UNSUPPORTED;
  }

  ZeroMem (&Black, sizeof (Black));
  return This->Blt (
                 This,
                 &Black,
                 EfiBltVideoFill,
                 0,
                 0,
                 0,
                 0,
                 MINE_RISC_CRAFT_WIDTH,
                 MINE_RISC_CRAFT_HEIGHT,
                 0
                 );
}

STATIC
EFI_STATUS
EFIAPI
GopBlt (
  IN EFI_GRAPHICS_OUTPUT_PROTOCOL          *This,
  IN EFI_GRAPHICS_OUTPUT_BLT_PIXEL         *BltBuffer OPTIONAL,
  IN EFI_GRAPHICS_OUTPUT_BLT_OPERATION    BltOperation,
  IN UINTN                                 SourceX,
  IN UINTN                                 SourceY,
  IN UINTN                                 DestinationX,
  IN UINTN                                 DestinationY,
  IN UINTN                                 Width,
  IN UINTN                                 Height,
  IN UINTN                                 Delta OPTIONAL
  )
{
  UINTN  X;
  UINTN  Y;
  UINTN  BufferStride;
  UINTN  SourceOffset;
  UINTN  DestinationOffset;
  UINT64 Address;
  UINT32 PixelValue;
  UINT32 *Temporary;
  EFI_GRAPHICS_OUTPUT_BLT_PIXEL Pixel;
  EFI_GRAPHICS_OUTPUT_BLT_PIXEL *Buffer;

  if ((This == NULL) || (Width == 0) || (Height == 0)) {
    return EFI_INVALID_PARAMETER;
  }

  if ((BltOperation == EfiBltVideoToBltBuffer) ||
      (BltOperation == EfiBltVideoToVideo)) {
    if ((SourceX + Width > MINE_RISC_CRAFT_WIDTH) ||
        (SourceY + Height > MINE_RISC_CRAFT_HEIGHT)) {
      return EFI_INVALID_PARAMETER;
    }
  }

  if ((BltOperation == EfiBltVideoFill) ||
      (BltOperation == EfiBltBufferToVideo) ||
      (BltOperation == EfiBltVideoToVideo)) {
    if ((DestinationX + Width > MINE_RISC_CRAFT_WIDTH) ||
        (DestinationY + Height > MINE_RISC_CRAFT_HEIGHT)) {
      return EFI_INVALID_PARAMETER;
    }
  }

  if ((BltOperation == EfiBltBufferToVideo) ||
      (BltOperation == EfiBltVideoToBltBuffer)) {
    if (BltBuffer == NULL) {
      return EFI_INVALID_PARAMETER;
    }
  }

  if (BltOperation == EfiBltVideoFill) {
    if (BltBuffer == NULL) {
      return EFI_INVALID_PARAMETER;
    }
    Pixel = *BltBuffer;
    for (Y = 0; Y < Height; ++Y) {
      for (X = 0; X < Width; ++X) {
        Address = MINE_RISC_CRAFT_FB_BASE +
                  ((DestinationY + Y) * MINE_RISC_CRAFT_STRIDE) +
                  ((DestinationX + X) * sizeof (Pixel));
        CopyMem (&PixelValue, &Pixel, sizeof (PixelValue));
        MmioWrite32 ((UINTN)Address, PixelValue);
      }
    }
    return EFI_SUCCESS;
  }

  if (BltOperation == EfiBltBufferToVideo) {
    BufferStride = (Delta == 0) ? Width * sizeof (*BltBuffer) : Delta;
    Buffer = (EFI_GRAPHICS_OUTPUT_BLT_PIXEL *)((UINT8 *)BltBuffer +
             (SourceY * BufferStride) + (SourceX * sizeof (*BltBuffer)));
    for (Y = 0; Y < Height; ++Y) {
      for (X = 0; X < Width; ++X) {
        Pixel = Buffer[X];
        Address = MINE_RISC_CRAFT_FB_BASE +
                  ((DestinationY + Y) * MINE_RISC_CRAFT_STRIDE) +
                  ((DestinationX + X) * sizeof (Pixel));
        CopyMem (&PixelValue, &Pixel, sizeof (PixelValue));
        MmioWrite32 ((UINTN)Address, PixelValue);
      }
      Buffer = (EFI_GRAPHICS_OUTPUT_BLT_PIXEL *)((UINT8 *)Buffer + BufferStride);
    }
    return EFI_SUCCESS;
  }

  if (BltOperation == EfiBltVideoToBltBuffer) {
    BufferStride = (Delta == 0) ? Width * sizeof (*BltBuffer) : Delta;
    Buffer = (EFI_GRAPHICS_OUTPUT_BLT_PIXEL *)((UINT8 *)BltBuffer +
             (DestinationY * BufferStride) + (DestinationX * sizeof (*BltBuffer)));
    for (Y = 0; Y < Height; ++Y) {
      for (X = 0; X < Width; ++X) {
        Address = MINE_RISC_CRAFT_FB_BASE +
                  ((SourceY + Y) * MINE_RISC_CRAFT_STRIDE) +
                  ((SourceX + X) * sizeof (Pixel));
        PixelValue = MmioRead32 ((UINTN)Address);
        CopyMem (&Pixel, &PixelValue, sizeof (Pixel));
        Buffer[X] = Pixel;
      }
      Buffer = (EFI_GRAPHICS_OUTPUT_BLT_PIXEL *)((UINT8 *)Buffer + BufferStride);
    }
    return EFI_SUCCESS;
  }

  if (BltOperation == EfiBltVideoToVideo) {
    Temporary = AllocatePool (Width * Height * sizeof (UINT32));
    if (Temporary == NULL) {
      return EFI_OUT_OF_RESOURCES;
    }
    for (Y = 0; Y < Height; ++Y) {
      for (X = 0; X < Width; ++X) {
        SourceOffset = ((SourceY + Y) * MINE_RISC_CRAFT_STRIDE) +
                       ((SourceX + X) * sizeof (Pixel));
        Temporary[Y * Width + X] = MmioRead32 ((UINTN)(MINE_RISC_CRAFT_FB_BASE + SourceOffset));
      }
    }
    for (Y = 0; Y < Height; ++Y) {
      for (X = 0; X < Width; ++X) {
        DestinationOffset = ((DestinationY + Y) * MINE_RISC_CRAFT_STRIDE) +
                            ((DestinationX + X) * sizeof (Pixel));
        MmioWrite32 ((UINTN)(MINE_RISC_CRAFT_FB_BASE + DestinationOffset),
                     Temporary[Y * Width + X]);
      }
    }
    FreePool (Temporary);
    return EFI_SUCCESS;
  }

  return EFI_UNSUPPORTED;
}

EFI_STATUS
EFIAPI
MineRISCraftGopEntryPoint (
  IN EFI_HANDLE        ImageHandle,
  IN EFI_SYSTEM_TABLE  *SystemTable
  )
{
  ZeroMem (&mInfo, sizeof (mInfo));
  mInfo.Version = 0;
  mInfo.HorizontalResolution = MINE_RISC_CRAFT_WIDTH;
  mInfo.VerticalResolution = MINE_RISC_CRAFT_HEIGHT;
  mInfo.PixelFormat = PixelBlueGreenRedReserved8BitPerColor;
  mInfo.PixelsPerScanLine = MINE_RISC_CRAFT_WIDTH;

  ZeroMem (&mMode, sizeof (mMode));
  mMode.MaxMode = 1;
  mMode.Mode = 0;
  mMode.Info = &mInfo;
  mMode.SizeOfInfo = sizeof (mInfo);
  mMode.FrameBufferBase = MINE_RISC_CRAFT_FB_BASE;
  mMode.FrameBufferSize = MINE_RISC_CRAFT_SIZE;

  mGop.QueryMode = GopQueryMode;
  mGop.SetMode = GopSetMode;
  mGop.Blt = GopBlt;
  mGop.Mode = &mMode;

  return gBS->InstallProtocolInterface (
                &mHandle,
                &gEfiGraphicsOutputProtocolGuid,
                EFI_NATIVE_INTERFACE,
                &mGop
                );
}
