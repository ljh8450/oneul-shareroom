type Choice<T extends string> = { id: T; label: string; count?: number };

export function ChoiceBar<T extends string>({ label, options, value, onChoose }: {
  label: string; options: Choice<T>[]; value: T; onChoose: (id: T) => void;
}) {
  return <div className="choice-bar" role="group" aria-label={label}>
    {options.map(option => <button type="button" key={option.id} aria-pressed={value === option.id}
      onClick={() => onChoose(option.id)}>
      {option.label}{option.count != null && <> <span>{option.count}</span></>}
    </button>)}
  </div>;
}
