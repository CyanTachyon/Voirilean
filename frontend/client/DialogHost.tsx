import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { Modal } from "./Modal";

export interface ConfirmDialogOptions {
  title: string;
  message: string;
  confirmLabel?: string;
  cancelLabel?: string;
  danger?: boolean;
}

export interface PromptDialogOptions extends ConfirmDialogOptions {
  defaultValue?: string;
  placeholder?: string;
}

type DialogRequest =
  | {
      kind: "confirm";
      options: ConfirmDialogOptions;
      resolve: (confirmed: boolean) => void;
    }
  | {
      kind: "prompt";
      options: PromptDialogOptions;
      resolve: (value: string | null) => void;
    };

type DialogListener = (req: DialogRequest) => void;

const listeners = new Set<DialogListener>();
const pendingQueue: DialogRequest[] = [];

function enqueueDialog(req: DialogRequest) {
  if (listeners.size === 0) {
    pendingQueue.push(req);
    return;
  }
  for (const fn of listeners) {
    fn(req);
    break;
  }
}

export function confirmDialog(options: ConfirmDialogOptions): Promise<boolean> {
  return new Promise<boolean>(resolve => {
    enqueueDialog({ kind: "confirm", options, resolve });
  });
}

export function promptDialog(options: PromptDialogOptions): Promise<string | null> {
  return new Promise<string | null>(resolve => {
    enqueueDialog({ kind: "prompt", options, resolve });
  });
}

export function DialogHost() {
  const [queue, setQueue] = useState<DialogRequest[]>([]);
  const [inputValue, setInputValue] = useState("");
  const inputRef = useRef<HTMLInputElement | null>(null);
  const confirmBtnRef = useRef<HTMLButtonElement | null>(null);

  const active = queue[0] || null;

  useEffect(() => {
    const push: DialogListener = req => {
      setQueue(prev => [...prev, req]);
    };
    listeners.add(push);
    if (pendingQueue.length > 0) {
      const drained = pendingQueue.splice(0, pendingQueue.length);
      setQueue(prev => [...prev, ...drained]);
    }
    return () => {
      listeners.delete(push);
    };
  }, []);

  useEffect(() => {
    if (!active) return;
    if (active.kind === "prompt") {
      setInputValue(active.options.defaultValue ?? "");
    }
  }, [active]);

  useEffect(() => {
    if (!active) return;
    const raf = window.requestAnimationFrame(() => {
      if (active.kind === "prompt" && inputRef.current) {
        inputRef.current.focus();
        inputRef.current.select();
      } else {
        confirmBtnRef.current?.focus();
      }
    });
    return () => window.cancelAnimationFrame(raf);
  }, [active]);

  const finishActive = useCallback(
    (confirmed: boolean) => {
      if (!active) return;
      const current = active;
      setQueue(prev => prev.slice(1));
      if (current.kind === "confirm") {
        current.resolve(confirmed);
      } else {
        current.resolve(confirmed ? inputValue : null);
      }
    },
    [active, inputValue],
  );

  const handleClose = useCallback(() => finishActive(false), [finishActive]);

  if (!active) return null;

  const { title, message, confirmLabel, cancelLabel, danger } = active.options;

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault();
    finishActive(true);
  };

  return (
    <Modal
      open
      title={title}
      captureEscape
      backdropClassName="vl-dialog-backdrop"
      modalClassName="vl-dialog-modal"
      closeLabel="关闭对话框"
      noScrollWrapper
      onClose={handleClose}
    >
      <form className="vl-modal-body" onSubmit={handleSubmit}>
        <p className="vl-dialog-message">{message}</p>

        {active.kind === "prompt" && (
          <input
            ref={inputRef}
            type="text"
            className="vl-input"
            value={inputValue}
            placeholder={active.options.placeholder}
            onChange={e => setInputValue(e.target.value)}
          />
        )}

        <div className="vl-dialog-actions">
          <button type="button" className="vl-btn" onClick={handleClose}>
            {cancelLabel || "取消"}
          </button>
          <button
            ref={confirmBtnRef}
            type="submit"
            className={`vl-btn ${danger ? "danger" : "primary"}`}
          >
            {confirmLabel || "确定"}
          </button>
        </div>
      </form>
    </Modal>
  );
}
