"use client";

import { type FormEvent, startTransition, useActionState, useEffect, useRef } from "react";
import type { ActionResult } from "@/lib/studio/errors";
import { idle } from "@/lib/studio/errors";

type FormAction<T> = (previous: ActionResult<T>, form: FormData) => Promise<ActionResult<T>>;

/**
 * useActionState wired so a failed submission keeps what the artist typed. React resets uncontrolled fields after
 * every form action, including failed ones; with JavaScript running we submit through a transition instead (no
 * automatic reset) and clear the form only on success. Without JavaScript the native `action` still works.
 */
export function useFormAction<T>(action: FormAction<T>) {
  const [state, dispatch, pending] = useActionState<ActionResult<T>, FormData>(action, idle);
  const formRef = useRef<HTMLFormElement>(null);

  useEffect(() => {
    if (state.ok) formRef.current?.reset();
  }, [state]);

  function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    startTransition(() => dispatch(data));
  }

  return { state, pending, formProps: { ref: formRef, action: dispatch, onSubmit } } as const;
}
