import { Link } from 'react-router-dom';
import SplitWords from '../components/SplitWords';
import { useDocumentTitle } from '../lib/hooks';

export default function NotFoundPage() {
  useDocumentTitle('Not found');

  return (
    <div className="glass notfound">
      <span className="eyebrow">404</span>
      <div className="notfound__code display shine wipe">Lost</div>
      <p className="notfound__text">
        <SplitWords text="That page is not part of the console." delay={120} />
      </p>
      <Link to="/runs" className="notfound__link swap">
        <span className="swap__box">
          <span className="swap__a">← All runs</span>
          <span className="swap__b">← All runs</span>
        </span>
      </Link>
    </div>
  );
}
