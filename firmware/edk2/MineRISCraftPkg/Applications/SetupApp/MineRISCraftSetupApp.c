#include <Uefi.h>
#include <Guid/GlobalVariable.h>
#include <Library/UefiBootServicesTableLib.h>
#include <Library/UefiRuntimeServicesTableLib.h>
#include <Library/UefiLib.h>
#include <Library/BaseLib.h>
#include <Library/HiiLib.h>
#include <Library/UefiBootManagerLib.h>
#include <Library/MemoryAllocationLib.h>
#include <Library/BaseMemoryLib.h>
#include <Library/PrintLib.h>
#include <Protocol/GraphicsOutput.h>
#include <Protocol/AbsolutePointer.h>
#include <Protocol/SimpleTextIn.h>
#include <Protocol/HiiFont.h>
#include <Protocol/HiiImage.h>

#include "MineRISCraftSetupAppStrDefs.h"

#define UI_WIDTH  640
#define UI_HEIGHT 480
#define UI_LIST_TOP  112
#define UI_ROW_HEIGHT 44
#define UI_MAX_ROWS  5

#define COLOR_BG       0xFF101722
#define COLOR_PANEL    0xFF1B2736
#define COLOR_PANEL2   0xFF243448
#define COLOR_ACCENT   0xFF43B6A8
#define COLOR_TEXT     0xFFF0F4FA
#define COLOR_MUTED    0xFF9EADBF
#define COLOR_SELECTED 0xFF294F59

STATIC EFI_GUID mSetupPackageGuid =
  { 0xB6D2A1E4, 0x7C39, 0x4D6A, { 0x9E, 0x2B, 0x4F, 0x8C, 0x2D, 0x71, 0xA9, 0x05 } };

extern UINT8 MineRISCraftSetupAppStrings[];

STATIC EFI_HII_HANDLE mHiiHandle;
STATIC EFI_GRAPHICS_OUTPUT_PROTOCOL *mGop;
STATIC EFI_ABSOLUTE_POINTER_PROTOCOL *mPointer;
STATIC EFI_HII_FONT_PROTOCOL *mFont;
STATIC EFI_BOOT_MANAGER_LOAD_OPTION *mOptions;
STATIC UINTN mOptionCount;
STATIC UINTN mSelected;
STATIC UINTN mFirstVisible;
STATIC CHAR16 mStatus[128];
STATIC EFI_STRING_ID mStatusToken;
STATIC BOOLEAN mExitRequested;

STATIC
VOID
FillRect (
  IN UINTN X,
  IN UINTN Y,
  IN UINTN Width,
  IN UINTN Height,
  IN UINT32 Color
  )
{
  EFI_GRAPHICS_OUTPUT_BLT_PIXEL Pixel;

  if (mGop == NULL) {
    return;
  }
  Pixel.Blue = (UINT8)(Color & 0xff);
  Pixel.Green = (UINT8)((Color >> 8) & 0xff);
  Pixel.Red = (UINT8)((Color >> 16) & 0xff);
  Pixel.Reserved = 0;
  mGop->Blt (mGop, &Pixel, EfiBltVideoFill, 0, 0, X, Y, Width, Height, 0);
}

STATIC
VOID
DrawPointer (
  IN UINTN X,
  IN UINTN Y
  )
{
  FillRect (X > 5 ? X - 5 : 0, Y, 11, 2, COLOR_TEXT);
  FillRect (X, Y > 5 ? Y - 5 : 0, 2, 11, COLOR_TEXT);
}

STATIC
VOID
PrintAt (
  IN UINTN Column,
  IN UINTN Row,
  IN UINTN Attribute,
  IN CONST CHAR16 *Text
  )
{
  if (Text == NULL) {
    return;
  }
  gST->ConOut->SetCursorPosition (gST->ConOut, Column, Row);
  gST->ConOut->SetAttribute (gST->ConOut, Attribute);
  gST->ConOut->OutputString (gST->ConOut, (CHAR16 *)Text);
}

STATIC
VOID
DrawImageOutput (
  IN EFI_IMAGE_OUTPUT *Output,
  IN UINTN X,
  IN UINTN Y
  )
{
  if ((Output == NULL) || (mGop == NULL)) {
    return;
  }
  if (Output->Image.Bitmap != NULL) {
    mGop->Blt (
            mGop,
            Output->Image.Bitmap,
            EfiBltBufferToVideo,
            0,
            0,
            X,
            Y,
            Output->Width,
            Output->Height,
            0
            );
    FreePool (Output->Image.Bitmap);
  }
  FreePool (Output);
}

STATIC
VOID
DrawText (
  IN CONST CHAR16 *Text,
  IN UINTN X,
  IN UINTN Y,
  IN UINT32 Foreground,
  IN UINT32 Background
  )
{
  EFI_STATUS Status;
  EFI_FONT_DISPLAY_INFO DisplayInfo;
  EFI_IMAGE_OUTPUT *Output;
  EFI_GRAPHICS_OUTPUT_BLT_PIXEL ForegroundPixel;
  EFI_GRAPHICS_OUTPUT_BLT_PIXEL BackgroundPixel;

  if ((mFont == NULL) || (mGop == NULL) || (Text == NULL)) {
    return;
  }

  ZeroMem (&DisplayInfo, sizeof (DisplayInfo));
  ForegroundPixel.Blue = (UINT8)(Foreground & 0xff);
  ForegroundPixel.Green = (UINT8)((Foreground >> 8) & 0xff);
  ForegroundPixel.Red = (UINT8)((Foreground >> 16) & 0xff);
  ForegroundPixel.Reserved = 0;
  BackgroundPixel.Blue = (UINT8)(Background & 0xff);
  BackgroundPixel.Green = (UINT8)((Background >> 8) & 0xff);
  BackgroundPixel.Red = (UINT8)((Background >> 16) & 0xff);
  BackgroundPixel.Reserved = 0;
  DisplayInfo.ForegroundColor = ForegroundPixel;
  DisplayInfo.BackgroundColor = BackgroundPixel;
  DisplayInfo.FontInfoMask = EFI_FONT_INFO_SYS_FONT | EFI_FONT_INFO_SYS_STYLE;
  DisplayInfo.FontInfo.FontSize = 16;

  Output = NULL;
  Status = mFont->StringToImage (
                    mFont,
                    0,
                    Text,
                    &DisplayInfo,
                    &Output,
                    0,
                    0,
                    NULL,
                    NULL,
                    NULL
                    );
  if (!EFI_ERROR (Status)) {
    DrawImageOutput (Output, X, Y);
  } else {
    mFont = NULL;
  }
}

STATIC
VOID
DrawTextToken (
  IN EFI_STRING_ID Token,
  IN UINTN X,
  IN UINTN Y,
  IN UINT32 Foreground,
  IN UINT32 Background
  )
{
  EFI_STATUS Status;
  EFI_FONT_DISPLAY_INFO DisplayInfo;
  EFI_IMAGE_OUTPUT *Output;

  if ((mFont == NULL) || (mGop == NULL)) {
    return;
  }

  ZeroMem (&DisplayInfo, sizeof (DisplayInfo));
  DisplayInfo.ForegroundColor.Blue = (UINT8)(Foreground & 0xff);
  DisplayInfo.ForegroundColor.Green = (UINT8)((Foreground >> 8) & 0xff);
  DisplayInfo.ForegroundColor.Red = (UINT8)((Foreground >> 16) & 0xff);
  DisplayInfo.BackgroundColor.Blue = (UINT8)(Background & 0xff);
  DisplayInfo.BackgroundColor.Green = (UINT8)((Background >> 8) & 0xff);
  DisplayInfo.BackgroundColor.Red = (UINT8)((Background >> 16) & 0xff);
  DisplayInfo.FontInfoMask = EFI_FONT_INFO_SYS_FONT | EFI_FONT_INFO_SYS_STYLE;
  DisplayInfo.FontInfo.FontSize = 16;

  Output = NULL;
  Status = mFont->StringIdToImage (
                    mFont,
                    0,
                    mHiiHandle,
                    Token,
                    NULL,
                    &DisplayInfo,
                    &Output,
                    0,
                    0,
                    NULL,
                    NULL,
                    NULL
                    );
  if (Status == EFI_WARN_UNKNOWN_GLYPH) {
    if (Output != NULL) {
      if (Output->Image.Bitmap != NULL) FreePool (Output->Image.Bitmap);
      FreePool (Output);
      Output = NULL;
    }
    Status = mFont->StringIdToImage (
                      mFont,
                      0,
                      mHiiHandle,
                      Token,
                      "en-US",
                      &DisplayInfo,
                      &Output,
                      0,
                      0,
                      NULL,
                      NULL,
                      NULL
                      );
  }
  if (!EFI_ERROR (Status)) {
    DrawImageOutput (Output, X, Y);
  } else {
    mFont = NULL;
  }
}

STATIC
VOID
SetStatusToken (
  IN EFI_STRING_ID Token
  )
{
  EFI_STRING Text;

  mStatusToken = Token;
  Text = HiiGetString (mHiiHandle, Token, NULL);
  if (Text != NULL) {
    StrCpyS (mStatus, ARRAY_SIZE (mStatus), Text);
    FreePool (Text);
  }
}

STATIC
VOID
PrintHiiAt (
  IN UINTN Column,
  IN UINTN Row,
  IN UINTN Attribute,
  IN EFI_STRING_ID Token
  )
{
  EFI_STRING Text;

  Text = HiiGetString (mHiiHandle, Token, NULL);
  if (Text != NULL) {
    PrintAt (Column, Row, Attribute, Text);
    FreePool (Text);
  }
}

STATIC
UINTN
BootOrderPosition (
  IN UINT16  OptionNumber,
  IN UINT16  *Order,
  IN UINTN   Count
  )
{
  UINTN Index;

  for (Index = 0; Index < Count; ++Index) {
    if (Order[Index] == OptionNumber) {
      return Index;
    }
  }
  return MAX_UINTN;
}

STATIC
VOID
SortBootOptionsByBootOrder (
  VOID
  )
{
  EFI_STATUS Status;
  UINTN Size;
  UINTN Count;
  UINTN Index;
  UINTN Position;
  UINTN PreviousPosition;
  UINTN Insert;
  UINT16 *Order;
  EFI_BOOT_MANAGER_LOAD_OPTION Temporary;

  if ((mOptions == NULL) || (mOptionCount < 2)) {
    return;
  }

  Size = 0;
  Status = gRT->GetVariable (L"BootOrder", &gEfiGlobalVariableGuid, NULL, &Size, NULL);
  if ((Status != EFI_BUFFER_TOO_SMALL) || (Size < sizeof (UINT16))
      || ((Size % sizeof (UINT16)) != 0)) {
    return;
  }

  Order = AllocatePool (Size);
  if (Order == NULL) {
    return;
  }
  Status = gRT->GetVariable (L"BootOrder", &gEfiGlobalVariableGuid, NULL, &Size, Order);
  if (EFI_ERROR (Status)) {
    FreePool (Order);
    return;
  }
  Count = Size / sizeof (UINT16);

  for (Index = 1; Index < mOptionCount; ++Index) {
    Temporary = mOptions[Index];
    Position = BootOrderPosition ((UINT16)Temporary.OptionNumber, Order, Count);
    Insert = Index;
    while (Insert > 0) {
      PreviousPosition = BootOrderPosition (
                           (UINT16)mOptions[Insert - 1].OptionNumber,
                           Order,
                           Count
                           );
      if (PreviousPosition <= Position) {
        break;
      }
      mOptions[Insert] = mOptions[Insert - 1];
      --Insert;
    }
    mOptions[Insert] = Temporary;
  }

  FreePool (Order);
}

STATIC
VOID
ReadBootOptions (
  VOID
  )
{
  if (mOptions != NULL) {
    EfiBootManagerFreeLoadOptions (mOptions, mOptionCount);
    mOptions = NULL;
    mOptionCount = 0;
  }

  mOptions = EfiBootManagerGetLoadOptions (&mOptionCount, LoadOptionTypeBoot);
  SortBootOptionsByBootOrder ();
  if (mOptionCount == 0) {
    mSelected = 0;
    mFirstVisible = 0;
  } else {
    if (mSelected >= mOptionCount) {
      mSelected = mOptionCount - 1;
    }
    if (mSelected < mFirstVisible) {
      mFirstVisible = mSelected;
    } else if (mSelected >= mFirstVisible + UI_MAX_ROWS) {
      mFirstVisible = mSelected - UI_MAX_ROWS + 1;
    }
  }
}

STATIC
VOID
ReloadBootOptions (
  VOID
  )
{
  EfiBootManagerRefreshAllBootOption ();
  ReadBootOptions ();
  SetStatusToken (mOptionCount == 0
                  ? STRING_TOKEN (STR_STATUS_NO_BOOT)
                  : STRING_TOKEN (STR_STATUS_REFRESHED));
}

STATIC
VOID
MoveBootOption (
  IN UINT16 OptionNumber,
  IN INTN Direction
  )
{
  EFI_STATUS Status;
  UINTN Size;
  UINT32 Attributes;
  UINT16 *Order;
  UINTN Count;
  UINTN Index;
  UINTN Target;
  UINT16 Temporary;

  Size = 0;
  Status = gRT->GetVariable (L"BootOrder", &gEfiGlobalVariableGuid, &Attributes, &Size, NULL);
  if (Status != EFI_BUFFER_TOO_SMALL || Size < sizeof (UINT16)) {
    return;
  }

  Order = AllocatePool (Size);
  if (Order == NULL) {
    return;
  }
  Status = gRT->GetVariable (L"BootOrder", &gEfiGlobalVariableGuid, &Attributes, &Size, Order);
  if (EFI_ERROR (Status)) {
    FreePool (Order);
    return;
  }

  Count = Size / sizeof (UINT16);
  for (Index = 0; Index < Count; ++Index) {
    if (Order[Index] == OptionNumber) {
      break;
    }
  }
  if (Index == Count) {
    FreePool (Order);
    return;
  }

  if (Direction < 0) {
    if (Index == 0) {
      FreePool (Order);
      return;
    }
    Target = Index - 1;
  } else {
    if (Index + 1 >= Count) {
      FreePool (Order);
      return;
    }
    Target = Index + 1;
  }

  Temporary = Order[Index];
  Order[Index] = Order[Target];
  Order[Target] = Temporary;
  Status = gRT->SetVariable (
                  L"BootOrder",
                  &gEfiGlobalVariableGuid,
                  EFI_VARIABLE_NON_VOLATILE | EFI_VARIABLE_BOOTSERVICE_ACCESS |
                  EFI_VARIABLE_RUNTIME_ACCESS,
                  Size,
                  Order
                  );
  FreePool (Order);
  if (!EFI_ERROR (Status)) {
    ReadBootOptions ();
    SetStatusToken (STRING_TOKEN (STR_STATUS_PRIORITY_SAVED));
  }
}

STATIC
VOID
ToggleLanguage (
  VOID
  )
{
  EFI_STATUS Status;
  CHAR8 Language[16];
  UINTN Size;
  CONST CHAR8 *Next;

  ZeroMem (Language, sizeof (Language));
  Size = sizeof (Language);
  Status = gRT->GetVariable (L"PlatformLang", &gEfiGlobalVariableGuid, NULL, &Size, Language);
  if (!EFI_ERROR (Status) && (AsciiStrnCmp (Language, "ja-JP", 5) == 0)) {
    Next = "en-US";
  } else {
    Next = "ja-JP";
  }

  Status = gRT->SetVariable (
                  L"PlatformLang",
                  &gEfiGlobalVariableGuid,
                  EFI_VARIABLE_NON_VOLATILE | EFI_VARIABLE_BOOTSERVICE_ACCESS |
                  EFI_VARIABLE_RUNTIME_ACCESS,
                  AsciiStrLen (Next) + 1,
                  (VOID *)Next
                  );
  if (!EFI_ERROR (Status)) {
    SetStatusToken (STRING_TOKEN (STR_STATUS_LANGUAGE_SAVED));
  }
}

STATIC
VOID
BootSelected (
  VOID
  )
{
  if ((mOptions == NULL) || (mOptionCount == 0) || (mSelected >= mOptionCount)) {
    return;
  }
  EfiBootManagerBoot (&mOptions[mSelected]);
  SetStatusToken (STRING_TOKEN (STR_STATUS_BOOT_RETURNED));
}

STATIC
VOID
DrawUi (
  IN UINTN PointerX,
  IN UINTN PointerY,
  IN BOOLEAN DrawCursor
  )
{
  UINTN Index;
  UINTN VisibleCount;
  UINTN RowY;
  UINTN OptionIndex;
  CHAR16 Line[96];
  UINT32 PanelBackground;

  if (mFont == NULL) {
    gST->ConOut->ClearScreen (gST->ConOut);
  }
  FillRect (0, 0, UI_WIDTH, UI_HEIGHT, COLOR_BG);
  FillRect (18, 16, 604, 62, COLOR_PANEL);
  FillRect (18, 88, 604, 284, COLOR_PANEL);
  FillRect (18, 382, 604, 78, COLOR_PANEL);

  if (mFont == NULL) {
    PrintHiiAt (3, 1, EFI_TEXT_ATTR (EFI_WHITE, EFI_BLUE), STRING_TOKEN (STR_SETUP_TITLE));
    PrintHiiAt (3, 3, EFI_TEXT_ATTR (EFI_LIGHTGRAY, EFI_BLACK), STRING_TOKEN (STR_SETUP_SUBTITLE));
    PrintHiiAt (4, 6, EFI_TEXT_ATTR (EFI_LIGHTCYAN, EFI_BLACK), STRING_TOKEN (STR_BOOT_DEVICES));
  } else {
    DrawTextToken (STRING_TOKEN (STR_SETUP_TITLE), 32, 28, COLOR_TEXT, COLOR_PANEL);
    DrawTextToken (STRING_TOKEN (STR_SETUP_SUBTITLE), 32, 54, COLOR_MUTED, COLOR_PANEL);
    DrawTextToken (STRING_TOKEN (STR_BOOT_DEVICES), 38, 98, COLOR_ACCENT, COLOR_PANEL);
  }

  VisibleCount = (mOptionCount > mFirstVisible) ? mOptionCount - mFirstVisible : 0;
  if (VisibleCount > UI_MAX_ROWS) {
    VisibleCount = UI_MAX_ROWS;
  }
  if (VisibleCount == 0) {
    if (mFont != NULL) {
      DrawTextToken (STRING_TOKEN (STR_NO_BOOT_OPTIONS), 48, 140, COLOR_MUTED, COLOR_PANEL);
    } else {
      PrintHiiAt (6, 9, EFI_TEXT_ATTR (EFI_YELLOW, EFI_BLACK), STRING_TOKEN (STR_NO_BOOT_OPTIONS));
    }
  } else {
    for (Index = 0; Index < VisibleCount; ++Index) {
      OptionIndex = mFirstVisible + Index;
      RowY = UI_LIST_TOP + Index * UI_ROW_HEIGHT;
      PanelBackground = (OptionIndex == mSelected) ? COLOR_SELECTED : COLOR_PANEL;
      FillRect (32, RowY, 576, 38, PanelBackground);
      UnicodeSPrint (Line, sizeof (Line), L"%02u  %.48s", OptionIndex + 1, mOptions[OptionIndex].Description);
      if (mFont != NULL) {
        DrawText (Line, 48, RowY + 10, COLOR_TEXT, PanelBackground);
      } else {
        PrintAt (5, 8 + Index * 2,
                 OptionIndex == mSelected ? EFI_TEXT_ATTR (EFI_WHITE, EFI_BLUE)
                                    : EFI_TEXT_ATTR (EFI_LIGHTGRAY, EFI_BLACK),
                 Line);
      }
    }
  }

  FillRect (24, 390, 92, 38, COLOR_PANEL2);
  FillRect (120, 390, 92, 38, COLOR_PANEL2);
  FillRect (320, 390, 120, 38, COLOR_PANEL2);
  FillRect (448, 390, 150, 38, COLOR_PANEL2);
  FillRect (24, 438, 126, 38, COLOR_PANEL2);
  FillRect (160, 438, 140, 38, COLOR_ACCENT);

  if (mFont != NULL) {
    DrawTextToken (STRING_TOKEN (STR_MOVE_UP), 38, 401, COLOR_TEXT, COLOR_PANEL2);
    DrawTextToken (STRING_TOKEN (STR_MOVE_DOWN), 130, 401, COLOR_TEXT, COLOR_PANEL2);
    DrawTextToken (STRING_TOKEN (STR_REFRESH), 345, 401, COLOR_TEXT, COLOR_PANEL2);
    DrawTextToken (STRING_TOKEN (STR_LANGUAGE), 470, 401, COLOR_TEXT, COLOR_PANEL2);
    DrawTextToken (STRING_TOKEN (STR_EXIT), 36, 448, COLOR_TEXT, COLOR_PANEL2);
    DrawTextToken (STRING_TOKEN (STR_BOOT_NOW), 176, 448, COLOR_BG, COLOR_ACCENT);
    if (mStatusToken != 0) {
      DrawTextToken (mStatusToken, 32, 428, COLOR_MUTED, COLOR_PANEL);
    } else {
      DrawText (mStatus, 32, 428, COLOR_MUTED, COLOR_PANEL);
    }
  } else {
    PrintHiiAt (3, 20, EFI_TEXT_ATTR (EFI_LIGHTGRAY, EFI_BLACK), STRING_TOKEN (STR_MOVE_UP));
    PrintHiiAt (18, 20, EFI_TEXT_ATTR (EFI_LIGHTGRAY, EFI_BLACK), STRING_TOKEN (STR_MOVE_DOWN));
    PrintHiiAt (37, 20, EFI_TEXT_ATTR (EFI_LIGHTCYAN, EFI_BLACK), STRING_TOKEN (STR_REFRESH));
    PrintHiiAt (54, 20, EFI_TEXT_ATTR (EFI_LIGHTCYAN, EFI_BLACK), STRING_TOKEN (STR_LANGUAGE));
    PrintHiiAt (3, 22, EFI_TEXT_ATTR (EFI_LIGHTGRAY, EFI_BLACK), STRING_TOKEN (STR_EXIT));
    PrintHiiAt (18, 22, EFI_TEXT_ATTR (EFI_GREEN, EFI_BLACK), STRING_TOKEN (STR_BOOT_NOW));
    PrintAt (3, 24, EFI_TEXT_ATTR (EFI_YELLOW, EFI_BLACK), mStatus);
  }

  if (DrawCursor && (PointerX < UI_WIDTH) && (PointerY < UI_HEIGHT)) {
    DrawPointer (PointerX, PointerY);
  }
}

STATIC
VOID
HandlePointerClick (
  IN UINTN X,
  IN UINTN Y
  )
{
  if ((Y >= UI_LIST_TOP) && (Y < UI_LIST_TOP + UI_MAX_ROWS * UI_ROW_HEIGHT)) {
    UINTN Row;
    Row = (Y - UI_LIST_TOP) / UI_ROW_HEIGHT;
    if (mFirstVisible + Row < mOptionCount) {
      mSelected = mFirstVisible + Row;
    }
    return;
  }

  if ((Y >= 390) && (Y < 438)) {
    if ((X >= 24) && (X < 116) && (mOptions != NULL) && (mSelected < mOptionCount)) {
      MoveBootOption (mOptions[mSelected].OptionNumber, -1);
    } else if ((X >= 120) && (X < 212) && (mOptions != NULL) && (mSelected < mOptionCount)) {
      MoveBootOption (mOptions[mSelected].OptionNumber, 1);
    } else if ((X >= 320) && (X < 440)) {
      ReloadBootOptions ();
    } else if ((X >= 448) && (X < 600)) {
      ToggleLanguage ();
    }
    return;
  }

  if ((Y >= 438) && (Y < 478)) {
    if ((X >= 24) && (X < 150)) {
      mExitRequested = TRUE;
      return;
    }
    if ((X >= 160) && (X < 300)) {
      BootSelected ();
    }
  }
}

EFI_STATUS
EFIAPI
UefiMain (
  IN EFI_HANDLE        ImageHandle,
  IN EFI_SYSTEM_TABLE  *SystemTable
  )
{
  EFI_STATUS Status;
  EFI_INPUT_KEY Key;
  EFI_ABSOLUTE_POINTER_STATE PointerState;
  UINT32 PreviousButtons;
  UINTN PointerX;
  UINTN PointerY;
  BOOLEAN HavePointer;

  mHiiHandle = HiiAddPackages (&mSetupPackageGuid, ImageHandle, MineRISCraftSetupAppStrings, NULL);
  if (mHiiHandle == NULL) {
    return EFI_OUT_OF_RESOURCES;
  }

  gBS->LocateProtocol (&gEfiGraphicsOutputProtocolGuid, NULL, (VOID **)&mGop);
  gBS->LocateProtocol (&gEfiHiiFontProtocolGuid, NULL, (VOID **)&mFont);
  if (mGop == NULL) {
    mFont = NULL;
  }
  Status = gBS->LocateProtocol (&gEfiAbsolutePointerProtocolGuid, NULL, (VOID **)&mPointer);
  HavePointer = !EFI_ERROR (Status);
  PointerX = UI_WIDTH / 2;
  PointerY = UI_HEIGHT / 2;
  PreviousButtons = 0;

  ReloadBootOptions ();
  while (!mExitRequested) {
    DrawUi (PointerX, PointerY, HavePointer);

    Status = gST->ConIn->ReadKeyStroke (gST->ConIn, &Key);
    if (!EFI_ERROR (Status)) {
      if (Key.ScanCode == SCAN_ESC) {
        break;
      } else if (Key.ScanCode == SCAN_UP) {
        if (mSelected > 0) {
          --mSelected;
          if (mSelected < mFirstVisible) mFirstVisible = mSelected;
        }
      } else if (Key.ScanCode == SCAN_DOWN) {
        if ((mSelected + 1) < mOptionCount) {
          ++mSelected;
          if (mSelected >= mFirstVisible + UI_MAX_ROWS) {
            mFirstVisible = mSelected - UI_MAX_ROWS + 1;
          }
        }
      } else if (Key.ScanCode == SCAN_F2) {
        ToggleLanguage ();
      } else if (Key.ScanCode == SCAN_F5) {
        ReloadBootOptions ();
      } else if (Key.UnicodeChar == CHAR_CARRIAGE_RETURN) {
        BootSelected ();
      }
    }

    if (HavePointer) {
      Status = mPointer->GetState (mPointer, &PointerState);
      if (!EFI_ERROR (Status)) {
        PointerX = (UINTN)PointerState.CurrentX;
        PointerY = (UINTN)PointerState.CurrentY;
        if ((PointerState.ActiveButtons != 0) && (PreviousButtons == 0)) {
          HandlePointerClick (PointerX, PointerY);
        }
        PreviousButtons = PointerState.ActiveButtons;
      }
    }

    gBS->Stall (50000);
  }

  if (mOptions != NULL) {
    EfiBootManagerFreeLoadOptions (mOptions, mOptionCount);
  }
  HiiRemovePackages (mHiiHandle);
  return EFI_SUCCESS;
}
