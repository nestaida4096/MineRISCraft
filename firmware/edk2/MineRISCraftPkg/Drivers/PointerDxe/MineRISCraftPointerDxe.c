#include <Uefi.h>
#include <Library/UefiBootServicesTableLib.h>
#include <Library/IoLib.h>
#include <Library/BaseLib.h>
#include <Library/BaseMemoryLib.h>
#include <Library/DebugLib.h>
#include <Protocol/AbsolutePointer.h>

#define MINE_RISC_CRAFT_POINTER_BASE  0x10004000U
#define POINTER_ID                   0x4d52504dU
#define POINTER_X                    0x04
#define POINTER_Y                    0x08
#define POINTER_BUTTONS              0x0c
#define POINTER_SEQUENCE             0x10

typedef struct {
  EFI_ABSOLUTE_POINTER_PROTOCOL  Protocol;
  EFI_ABSOLUTE_POINTER_MODE      Mode;
  EFI_ABSOLUTE_POINTER_STATE     LastState;
  EFI_EVENT                      TimerEvent;
  EFI_EVENT                      WaitEvent;
  UINT32                         LastSequence;
  UINT32                         NotifiedSequence;
  EFI_HANDLE                     Handle;
} MINE_RISC_CRAFT_POINTER;

STATIC MINE_RISC_CRAFT_POINTER mPointer;

STATIC
EFI_STATUS
EFIAPI
PointerReset (
  IN EFI_ABSOLUTE_POINTER_PROTOCOL  *This,
  IN BOOLEAN                        ExtendedVerification
  )
{
  MINE_RISC_CRAFT_POINTER *Pointer;
  Pointer = BASE_CR (This, MINE_RISC_CRAFT_POINTER, Protocol);
  Pointer->LastSequence = MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_SEQUENCE);
  Pointer->NotifiedSequence = Pointer->LastSequence;
  ZeroMem (&Pointer->LastState, sizeof (Pointer->LastState));
  return EFI_SUCCESS;
}

STATIC
EFI_STATUS
EFIAPI
PointerGetState (
  IN  EFI_ABSOLUTE_POINTER_PROTOCOL  *This,
  OUT EFI_ABSOLUTE_POINTER_STATE     *State
  )
{
  MINE_RISC_CRAFT_POINTER *Pointer;
  UINT32 Sequence;
  UINT32 Buttons;

  if (State == NULL) {
    return EFI_INVALID_PARAMETER;
  }

  Pointer = BASE_CR (This, MINE_RISC_CRAFT_POINTER, Protocol);
  Sequence = MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_SEQUENCE);
  if (Sequence == Pointer->LastSequence) {
    return EFI_NOT_READY;
  }

  State->CurrentX = MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_X);
  State->CurrentY = MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_Y);
  State->CurrentZ = 0;
  Buttons = MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_BUTTONS);
  if (Sequence != MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_SEQUENCE)) {
    return EFI_NOT_READY;
  }
  State->ActiveButtons = 0;
  if ((Buttons & 0x1) != 0) {
    State->ActiveButtons |= EFI_ABSP_TouchActive;
  }
  if ((Buttons & 0x6) != 0) {
    State->ActiveButtons |= EFI_ABS_AltActive;
  }

  Pointer->LastSequence = Sequence;
  CopyMem (&Pointer->LastState, State, sizeof (*State));
  return EFI_SUCCESS;
}

STATIC
VOID
EFIAPI
PointerWaitNotify (
  IN EFI_EVENT  Event,
  IN VOID       *Context
  )
{
  MINE_RISC_CRAFT_POINTER *Pointer;

  Pointer = (MINE_RISC_CRAFT_POINTER *)Context;
  if (MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_SEQUENCE) != Pointer->LastSequence) {
    gBS->SignalEvent (Event);
  }
}

STATIC
VOID
EFIAPI
PointerTimerNotify (
  IN EFI_EVENT  Event,
  IN VOID       *Context
  )
{
  MINE_RISC_CRAFT_POINTER *Pointer;
  UINT32 Sequence;

  Pointer = (MINE_RISC_CRAFT_POINTER *)Context;
  Sequence = MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_SEQUENCE);
  if (Sequence != Pointer->NotifiedSequence) {
    Pointer->NotifiedSequence = Sequence;
    gBS->SignalEvent (Pointer->WaitEvent);
  }
}

EFI_STATUS
EFIAPI
MineRISCraftPointerEntryPoint (
  IN EFI_HANDLE        ImageHandle,
  IN EFI_SYSTEM_TABLE  *SystemTable
  )
{
  EFI_STATUS Status;

  if (MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE) != POINTER_ID) {
    return EFI_NOT_FOUND;
  }

  ZeroMem (&mPointer, sizeof (mPointer));
  mPointer.Mode.AbsoluteMaxX = 639;
  mPointer.Mode.AbsoluteMaxY = 479;
  mPointer.Mode.Attributes = EFI_ABSP_SupportsAltActive;
  mPointer.Protocol.Reset = PointerReset;
  mPointer.Protocol.GetState = PointerGetState;
  mPointer.Protocol.Mode = &mPointer.Mode;

  Status = gBS->CreateEvent (
                  EVT_NOTIFY_WAIT,
                  TPL_CALLBACK,
                  PointerWaitNotify,
                  &mPointer,
                  &mPointer.WaitEvent
                  );
  if (EFI_ERROR (Status)) {
    return Status;
  }
  mPointer.Protocol.WaitForInput = mPointer.WaitEvent;

  Status = gBS->CreateEvent (
                  EVT_TIMER | EVT_NOTIFY_SIGNAL,
                  TPL_CALLBACK,
                  PointerTimerNotify,
                  &mPointer,
                  &mPointer.TimerEvent
                  );
  if (EFI_ERROR (Status)) {
    gBS->CloseEvent (mPointer.WaitEvent);
    return Status;
  }

  mPointer.LastSequence = MmioRead32 (MINE_RISC_CRAFT_POINTER_BASE + POINTER_SEQUENCE);
  mPointer.NotifiedSequence = mPointer.LastSequence;
  Status = gBS->SetTimer (mPointer.TimerEvent, TimerPeriodic, 100000);
  if (EFI_ERROR (Status)) {
    gBS->CloseEvent (mPointer.TimerEvent);
    gBS->CloseEvent (mPointer.WaitEvent);
    return Status;
  }

  Status = gBS->InstallProtocolInterface (
                  &mPointer.Handle,
                  &gEfiAbsolutePointerProtocolGuid,
                  EFI_NATIVE_INTERFACE,
                  &mPointer.Protocol
                  );
  if (EFI_ERROR (Status)) {
    gBS->SetTimer (mPointer.TimerEvent, TimerCancel, 0);
    gBS->CloseEvent (mPointer.TimerEvent);
    gBS->CloseEvent (mPointer.WaitEvent);
  }
  return Status;
}
